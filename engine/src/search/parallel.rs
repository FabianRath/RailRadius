//! Every place the search runs on several threads: its rounds cut their work into parts and hand them out here.
//! Results never depend on the threads or the parts. The browser's engine has one thread, which does the parts itself.

use std::ops::Range;
use std::panic::resume_unwind;
use std::sync::Mutex;
use std::thread;

// More parts than threads, so a thread whose parts take long leaves the others to the rest
const PARTS: usize = 32;

/// The threads a search works on, the calling one included. They live only as long as the work they are given.
#[derive(Clone, Copy)]
pub struct Workers {
    threads: usize,
}

impl Workers {
    pub fn new(threads: usize) -> Workers {
        Workers { threads: threads.max(1) }
    }

    // Known when the browser's engine is built, so it holds none of the thread code
    fn alone(&self) -> bool {
        cfg!(target_arch = "wasm32") || self.threads == 1
    }

    /// How many parts to cut work into: one on a single thread, which gains nothing from more.
    pub fn parts(&self) -> usize {
        if self.alone() { 1 } else { PARTS }
    }

    /// 0 up to `count` as one range per part, in order.
    pub fn ranges(&self, count: usize) -> Vec<Range<usize>> {
        let parts = self.parts();
        (0..parts).map(|part| count * part / parts..count * (part + 1) / parts).collect()
    }

    /// Works on every item, handing them out in order to whichever thread is free. A panic in the work goes on in
    /// the calling thread.
    pub fn for_each<T: Send>(&self, items: impl IntoIterator<Item = T, IntoIter: Send>, work: impl Fn(T) + Sync) {
        if self.alone() {
            items.into_iter().for_each(work);
            return;
        }
        let items = Mutex::new(items.into_iter());
        let work_on_items = || {
            loop {
                let next = items.lock().unwrap_or_else(|poisoned| poisoned.into_inner()).next();
                let Some(item) = next else { return };
                work(item);
            }
        };
        thread::scope(|scope| {
            let helpers: Vec<_> = (1..self.threads).map(|_| scope.spawn(work_on_items)).collect();
            work_on_items();
            for helper in helpers {
                if let Err(panic) = helper.join() {
                    resume_unwind(panic);
                }
            }
        });
    }

    /// What `work` makes of 0 up to `count`, in order.
    pub fn map<T: Send>(&self, count: usize, work: impl Fn(usize) -> T + Sync) -> Vec<T> {
        if self.alone() {
            return (0..count).map(work).collect();
        }
        let mut parts: Vec<Vec<T>> = Vec::new();
        parts.resize_with(self.parts(), Vec::new);
        self.for_each(parts.iter_mut().zip(self.ranges(count)), |(part, range)| part.extend(range.map(&work)));
        parts.into_iter().flatten().collect()
    }
}

#[cfg(test)]
mod tests {
    use std::panic::{AssertUnwindSafe, catch_unwind};

    use super::*;

    #[test]
    fn a_map_keeps_the_order_on_any_number_of_threads() {
        for threads in [1, 2, 7] {
            for count in [0, 5, 1_000] {
                let expected: Vec<usize> = (0..count).map(|i| i * 3).collect();
                assert_eq!(Workers::new(threads).map(count, |i| i * 3), expected);
            }
        }
    }

    #[test]
    fn a_panic_on_any_thread_reaches_the_caller_with_its_message() {
        let failed = catch_unwind(AssertUnwindSafe(|| Workers::new(4).for_each(0..100, |i| {
            if i == 57 {
                panic!("item {i}");
            }
        })));
        assert_eq!(failed.unwrap_err().downcast_ref::<String>().unwrap(), "item 57");
    }
}
