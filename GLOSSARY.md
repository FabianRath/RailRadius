# Glossary

Domain terms as the code and docs use them. Architecture words (module, interface, seam, …) are not listed here.

**City start**: a search from a whole city begins at all its stations at once, and reaches none of them. It finds the stations that the searches from each of them find together. Which stations are a city's is listed by hand, and one of them, the main station, stands for the city where only stations are known. In code: `City`, `Cities`; its ID begins with `city:`.
_Avoid_: metro area, station group (stops merged into one station).

**Search options**: what a search is: its start station or city, its max transfers (changes), the min and max wait at each change, its network mode, its horizon and the longest its journeys may take, if there is a limit. Equal options are the same search, so they share a stored result and a running search. In code: `SearchOptions`.
_Avoid_: search key, search parameters, query (the frontend's form state).

**Network mode**: which trains a search rides. Live, the default, rides only current timetables: what you see is what you can book. Theoretical also rides the trains of expired feeds, on a rolling calendar that repeats the weekdays they last ran, to show where the network reaches in principle; those trains count as having estimated days. Network reach rides every trip's stops, and the rail lines without timetable, without times or days, and shows only which stations the lines reach with up to N changes, not whether a train runs. In code: `NetworkMode`.

**Horizon**: how far ahead a search looks for the days its trains run. By default the next 4 weeks, as exact dates: a train that only runs later is not ridden, and the running days shown are those of the 4 weeks. On request the whole timetable, about a year, compared by weekday and 6-week period, which is slower and can join trains that share no date. In code: `SearchHorizon`.

**Line** (network reach): one stop pattern, the stations a trip calls at in order; trips with the same pattern, where passengers may board and leave alike, are one line, whatever their route, and an express and a stopping train of one route are two. Staying on a line is no change. In code: `StopPatterns`.

**Query**: what the search form holds, without the start station: the max transfers, whether the wait at changes is limited, the min and max wait, the journey-hours limit, its network mode and its horizon. With a start station it gives the Search options; an unlimited wait means the whole wait range a search allows, and the min and max wait are kept for when the limit is turned on again.
_Avoid_: search options (a query has no station, but has the wait-limit switch and the journey-hours limit).

**Admission**: what a search goes through before and while it runs. It is charged to the client's rate limit (1 token if its result is stored), joins an equal search running now, waits in the queue for a permit, and runs within the deadline. Admission ends in a result or a refusal. The warmer's searches skip the charge and the queue: they run only when a permit is free right now. In code: `SearchAdmission`.
_Avoid_: gate (`SearchGate` is only the permits and the queue), throttle.

**Refusal**: the client-safe "no" to a search, with its reason: invalid (400), too many searches (429), busy (503) or too slow (503). It goes to the client as the stream's error event or as the HTTP status, with a message meant for the user. In code: `SearchRefusal`.
_Avoid_: rejection, error (an error is a server fault, and its details are never shown to the client).

**Served graph**: the one snapshot of the merged rail network the app answers from: its stations, the timetable store, the trip infos, the feed timespans, the station search index (which alone holds the feeds' translated names), the lines without timetable and the cities that are one start. A load replaces it whole, in one step, so a reader sees the old one or the new one, never a mix. A search finishes on the one it started on, and its result keeps it. In code: `ServedGraph`, held by `TransitGraph`.
_Avoid_: graph (alone), network (the merged network a load is still building is `RailNetwork`).

**Admin access**: how the app tells the admin from everyone else. The admin proves itself with the token in the `X-Admin-Token` header, or with the cookie of an admin session started by dev login. Only the header opens the admin API, because a cookie would also be sent by a forged cross-site request; from a loopback address (the SSH tunnel) either one exempts a search from the rate limit. A wrong token counts against the client on an admin call, and on a search from a loopback address, and a client with too many is turned away from the admin API and loses its header's exemption. In code: `AdminAccess`.
_Avoid_: admin token (the token is only one of the two proofs), admin identity.

**Path**: one way a search reaches a station: its rides in order, with the transfers between them, the minutes from the first departure to the last arrival, the stations passed and the running days. A search shows one per station, the one with the fewest transfers, among journeys within the limit if there is one. In code: `CompactResult.PathSummary`, and as a journey `CompactResult.Journey`.
_Avoid_: route (a GTFS route is a line), connection (one leg between two stops).

**Running days**: the exact days, from today on and within the search's horizon, on which a whole path can be travelled: every ride runs on them and each transfer is caught. Shown with a label such as "Departs daily". In code: `ServiceDays`, worked out by `JourneyRunningDays`.
_Avoid_: service days (a trip's own days, before the journey's are worked out), calendar.

**Frequency**: how often a station can be reached the way its path shows: on how many of the next 28 days there is a journey with as many transfers at most a quarter slower than the fastest, or 30 minutes if that is more, and how many departures those days have together; from a city, trains that leave two of its stations in the same minute are two. Where a timetable the path needs ends sooner, only the days it covers count. The page says it as "7 a day" or "on 14 of 28 days". In code: `Frequency`, counted by the engine.
_Avoid_: running days (those of the one path shown).

**Same result**: what a change to the search or its data must keep. For every start and number of transfers, each station has the same paths with the same transfers, minutes, stations, rides boarded and left at the same stations and times, and the same running days. Which of two trains with the same stops and times a ride names may differ. Checked by the "same result" mode of the search oracle; the strict mode also wants the same trains. In code: `SearchSnapshot.RideFormat.STATIONS_AND_TIMES`.
_Avoid_: identical results, byte-identical (that is the strict mode).
