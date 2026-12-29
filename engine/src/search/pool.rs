//! The threads a search works on: helpers that live as long as the pool and sleep between searches. Work is handed
//! out in items to whichever thread is free; results never depend on the threads. In the browser the helpers are Web
//! Workers (`engine/js/thread-worker.js`).

use std::any::Any;
use std::cell::UnsafeCell;
use std::panic::{AssertUnwindSafe, catch_unwind, resume_unwind};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::thread::{self, Thread};

// How often a thread looks for the next work or the others' end before it sleeps: some 20 us, about what waking costs
const SPINS: u32 = 500;
const HELPER_STACK_BYTES: usize = 256 * 1024;

// The trips are cut finer than there are threads, so that one whose share takes long leaves the rest to the others
const LANES_PER_THREAD: usize = 2;

/// Locks, also after a holder panicked: a search that failed throws its scratch away.
pub fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// As [`lock`], for the only holder.
pub fn unpoisoned<T>(mutex: &mut Mutex<T>) -> &mut T {
    mutex.get_mut().unwrap_or_else(PoisonError::into_inner)
}

/// One lane's items: every so many one, as trips with many rides lie together, so every lane has some of each country's
/// parts.
pub fn into_lanes<T>(count: usize, items: impl Iterator<Item = T>) -> Vec<Vec<T>> {
    let mut lanes = Vec::new();
    lanes.resize_with(count, Vec::new);
    for (index, item) in items.enumerate() {
        lanes[index % count].push(item);
    }
    lanes
}

/// Sorts `len` items by their lane, in order within each: `put` gets each one's new place and its index. `start` gets
/// where each lane's items start, one more for the end.
#[inline(always)]
pub fn sort_into_lanes(start: &mut Vec<usize>, lanes: usize, len: usize, lane_of: impl Fn(usize) -> usize,
                       mut put: impl FnMut(usize, usize)) {
    // A lane's start stands one place on until its items are put there
    start.clear();
    start.resize(lanes + 2, 0);
    for index in 0..len {
        start[lane_of(index) + 2] += 1;
    }
    for lane in 1..start.len() {
        start[lane] += start[lane - 1];
    }
    for index in 0..len {
        let next = &mut start[lane_of(index) + 1];
        put(*next, index);
        *next += 1;
    }
}

type Work<'a> = dyn Fn(usize) + Sync + 'a;

/// What the threads share. The work's cells are written only while no helper is at work.
struct Shared {
    // Goes up with every work
    turn: AtomicU32,
    work: UnsafeCell<Option<&'static Work<'static>>>,
    caller: UnsafeCell<Option<Thread>>,
    working: AtomicUsize,
    ended: AtomicBool,
    panic: Mutex<Option<Box<dyn Any + Send>>>,
}

// SAFETY: a helper reads the cells only between a turn's start, which publishes them, and its own leaving of
// `working`; the caller writes them only when `working` is 0
unsafe impl Sync for Shared {}
unsafe impl Send for Shared {}

pub struct Pool {
    shared: Arc<Shared>,
    // Started with the first work that is worth it
    helpers: Vec<thread::JoinHandle<()>>,
    threads: usize,
}

impl Pool {
    /// A pool of this many threads, the calling one included.
    pub fn new(threads: usize) -> Pool {
        let shared = Arc::new(Shared {
            turn: AtomicU32::new(0),
            work: UnsafeCell::new(None),
            caller: UnsafeCell::new(None),
            working: AtomicUsize::new(0),
            ended: AtomicBool::new(false),
            panic: Mutex::new(None),
        });
        Pool { shared, helpers: Vec::new(), threads }
    }

    pub fn threads(&self) -> usize {
        self.threads
    }

    /// How many lanes to cut the trips into for work on all threads.
    pub fn lanes(&self) -> usize {
        self.threads * LANES_PER_THREAD
    }

    /// Fewer than wanted if they can't be started; the next work tries again.
    fn start_helpers(&mut self) {
        // The turn a new helper waits to see change
        let turn = self.shared.turn.load(Ordering::Relaxed);
        for index in self.helpers.len() + 1..self.threads {
            let of_helper = Arc::clone(&self.shared);
            let started = thread::Builder::new().stack_size(HELPER_STACK_BYTES)
                .spawn(move || help(&of_helper, index, turn));
            match started {
                Ok(helper) => self.helpers.push(helper),
                Err(_) => break,
            }
        }
    }

    /// Does the work once on every thread, each with its index; a panic in it goes on in the caller.
    fn on_every_thread(&mut self, work: &Work) {
        // SAFETY: no helper is at work, and each has let go of the work before this returns or unwinds
        unsafe {
            *self.shared.work.get() = Some(std::mem::transmute::<&Work, &'static Work<'static>>(work));
            *self.shared.caller.get() = Some(thread::current());
        }
        self.shared.working.store(self.helpers.len(), Ordering::Relaxed);
        self.shared.turn.fetch_add(1, Ordering::Release);
        for helper in &self.helpers {
            helper.thread().unpark();
        }
        let own = catch_unwind(AssertUnwindSafe(|| work(0)));
        wait_until(|| self.shared.working.load(Ordering::Acquire) == 0);
        if let Err(panic) = own {
            resume_unwind(panic);
        }
        let panic = lock(&self.shared.panic).take();
        if let Some(panic) = panic {
            resume_unwind(panic);
        }
    }

    /// Works on every item, handing them out in order; the work gets its thread's index with each. `Small` work stays
    /// on the calling thread.
    pub fn for_each<T: Send>(&mut self, small: bool, items: impl ExactSizeIterator<Item = T> + Send,
                             work: impl Fn(usize, T) + Sync) {
        if small || self.threads == 1 || items.len() < 2 {
            items.for_each(|item| work(0, item));
            return;
        }
        self.start_helpers();
        let items = Mutex::new(items);
        self.on_every_thread(&|thread| {
            loop {
                let next = lock(&items).next();
                let Some(item) = next else { return };
                work(thread, item);
            }
        });
    }
}

impl Drop for Pool {
    fn drop(&mut self) {
        self.shared.ended.store(true, Ordering::Relaxed);
        self.shared.turn.fetch_add(1, Ordering::Release);
        for helper in self.helpers.drain(..) {
            helper.thread().unpark();
            // A helper keeps its panics
            let _ = helper.join();
        }
    }
}

fn help(shared: &Shared, index: usize, mut turn: u32) {
    loop {
        wait_until(|| shared.turn.load(Ordering::Acquire) != turn);
        turn = turn.wrapping_add(1);
        if shared.ended.load(Ordering::Relaxed) {
            return;
        }
        // SAFETY: the turn's start published both, and the caller leaves them until this helper is done
        let (work, caller) = unsafe { ((*shared.work.get()).expect("work"), (*shared.caller.get()).clone()) };
        if let Err(panic) = catch_unwind(AssertUnwindSafe(|| work(index))) {
            *lock(&shared.panic) = Some(panic);
        }
        if shared.working.fetch_sub(1, Ordering::Release) == 1 {
            caller.expect("a caller").unpark();
        }
    }
}

/// Looks for a while, then sleeps between looks: whoever makes it true wakes this thread.
fn wait_until(is_true: impl Fn() -> bool) {
    for _ in 0..SPINS {
        if is_true() {
            return;
        }
        std::hint::spin_loop();
    }
    while !is_true() {
        thread::park();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn it_works_on_every_item_once_turn_after_turn() {
        for threads in [1, 2, 4] {
            let mut pool = Pool::new(threads);
            for turn in 0..300 {
                let mut items = vec![0; turn % 40];
                pool.for_each(false, items.iter_mut(), |_, item| *item += turn);
                assert!(items.iter().all(|&item| item == turn));
            }
        }
    }

    #[test]
    fn a_panic_reaches_the_caller_and_the_pool_goes_on() {
        let mut pool = Pool::new(4);
        for _ in 0..20 {
            let failed = catch_unwind(AssertUnwindSafe(|| {
                pool.for_each(false, 0..100, |_, item| assert!(item != 57, "item {item}"));
            }));
            assert_eq!(failed.unwrap_err().downcast_ref::<String>().unwrap(), "item 57");
        }
        pool.for_each(false, 0..100, |_, _| {});
    }
}
