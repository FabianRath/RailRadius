# GTFS sources outside the current set: worldwide survey (2026-11-29)

Companion to `docs/gtfs-sources.md`; sources in other formats (APIs, timetable pages, PDFs) are in [`timetable-sources-world.md`](timetable-sources-world.md). Feeds are named by publisher or host, never by download URL.

**Method.** Candidates came from three catalogues, read on 2026-11-29: the Transitous feed catalogue (168 region files, 2,980 static sources), the Mobility Database (MDB) CSV export (4,723 GTFS entries) and Transitland Atlas (4,027 GTFS feeds). Every candidate outside the European survey of 2026-10-05 (in git history, in `gtfs-sources.md`; plus Russia, Turkey and the Caucasus) was probed, as were all European sources added to Transitous since 2026-10-05 and every MDB European entry newer than the highest MDB id Transitous used then: **5,729 distinct URLs**. Each zip was read by HTTP range requests (central directory, `routes.txt`, `agency.txt`, then `feed_info.txt`/`calendar.txt`/`calendar_dates.txt` for the last service date). Servers without range support were downloaded in full only up to 80 MB. MDB entries were read from MDB's own mirror. No zip was kept on disk.

**Rail** means route types the loader keeps (2, 100–106, 109). Counts are rail routes / all routes. "Runs until" is `feed_info.feed_end_date` if set, otherwise the last date in the calendars. A feed counts as current if it runs past 2026-11-29. Licence comes from the publisher page where it could be read, otherwise from Transitous or MDB. **unclear** means no licence was found.

**Source column keys:** `T:xx` is the Transitous file `feeds/xx.json` (https://github.com/public-transport/transitous/tree/main/feeds), `MDB:n` is https://mobilitydatabase.org/feeds/gtfs/mdb-n (`MDB:tld-n`, `MDB:tdg-n` are the same pattern with that id), and `TL:id` is https://www.transit.land/feeds/id.

**Result:** 101 probe results with rail outside Europe. Merging mirrors of the same feed leaves 82 rail feeds, 71 of them current (feeds / current): North America 39 / 36, Latin America 5 / 3, Asia 25 / 23, Oceania 9 / 8, Africa 4 / 1. In Europe, 9 of the gaps from 2026-10-05 changed and 12 new rail feeds were found.

## North America

No passenger rail link to Europe or Asia. US and Canada form one network through Amtrak/VIA (Maple Leaf, Adirondack, Cascades). The Mexican network has no cross-border passenger service.

### United States

| Operator(s) | Publisher / host | Licence | Runs until | Current | Rail routes | Key | Connects | Notes | Source |
|---|---|---|---|---|---|---|---|---|---|
| Amtrak (+ Shore Line East, MARC and VIA Maple Leaf trips) | Amtrak (content.amtrak.com) | **unclear** (no terms on feed) | 2027-11-30 | yes | 49/64 | no | US/Canada backbone | 19 MB. Core feed for North America. | T:us, MDB:11 |
| Amtrak Vermonter, Ethan Allen | MDB mirror | **unclear** | 2027-05-01 | yes | 2/3 | no | Amtrak | Duplicates Amtrak. | MDB:2297 |
| Gold Runner (ex-San Joaquins) | Amtrak San Joaquins (CloudFront) | **unclear** | 2027-05-22 | yes | 1/15 | no | Amtrak | Also in Amtrak? Not checked. | TL:f-9q9-sanjoaquins, MDB:2295 |
| Capitol Corridor | CCJPA | agency terms | 2027-01-03 | yes | 1/3 | no | Amtrak | | T:us-ca, MDB:74 |
| Brightline | Brightline | **unclear** | 2027-08-31 | yes | 1/1 | no | Tri-Rail, SunRail | Miami–Orlando. | T:us, MDB:1126 |
| Metro-North | MTA | MTA data terms | 2027-05-23 | yes | 6/6 | no | Amtrak, CTDOT | | T:us-ny, MDB:524 |
| Long Island Rail Road | MTA | MTA data terms | 2027-02-28 | yes | 13/13 | no | Amtrak (Penn Station) | | T:us-ny, MDB:507 |
| Staten Island Railway | MTA NYCT subway feed | MTA data terms | 2027-05-15 | yes | 1/29 | no | isolated | Only SIR is type 2. | T:us-ny, MDB:516 |
| PATH | PANYNJ | **unclear** | 2026-06-01 (mirror) | expired | 7/7 (mirror) | no | NJT, Amtrak | The live PANYNJ feed tags PATH as subway (type 1), so the loader drops it. | MDB:517, T:us-ny |
| NJ Transit Rail | NJ Transit | developer terms | 2027-05-24 | yes | 13/16 | NJT site registration for some files | Amtrak, Metro-North, SEPTA | | T:us-nj, MDB:509 |
| SEPTA Regional Rail | SEPTA | developer terms | 2027-02-20 | yes | 13/13 | no | Amtrak, NJT | Original is a zip inside a zip (GitHub release); the MDB mirror is flat. | MDB:503, TL:f-dr4-septa~rail |
| MARC | Maryland MTA | **unclear** | 2027-11-26 | yes | 3/3 | no | Amtrak, VRE | | T:us-md, MDB:468 |
| Virginia Railway Express | VRE | **unclear** | 2027-02-27 | yes | 2/2 | no | Amtrak, MARC | | T:us-va, MDB:tld-61 |
| MBTA Commuter Rail (+ CapeFLYER) | MBTA | MassDOT developer agreement | 2026-12-12 | yes | 14/402 | no | Amtrak | Rolling feed. | T:us-ma, MDB:437 |
| Hartford Line | CTDOT (CTtransit) | CTtransit terms | 2027-10-04 | yes | 1/1 | no | Amtrak, Metro-North | | MDB:2840 |
| Metra | Metra | Metra licence agreement | 2026-12-31 | yes | 11/11 | no | Amtrak, South Shore | Header has spaces after commas. | T:us-il, MDB:2854 |
| South Shore Line | NICTD | **unclear** | 2030-12-31 | yes | 2/2 | no | Metra (Millennium) | | T:us-in, MDB:585 |
| SunRail | FDOT | SunRail GTFS page | 2026-12-31 | yes | 1/1 | no | Amtrak, Brightline | | T:us-fl, MDB:626 |
| Tri-Rail | SFRTA | **unclear** | 2026-10-20 | **expired** | 2/3 | no | Amtrak, Brightline | Both copies are expired (the Transitous one ended 2025-12-31). | MDB:3671, T:us-fl |
| DART: Trinity Railway Express, Silver Line | DART | DART legal notice | 2026-12-06 | yes | 2/92 | no | Amtrak (Dallas, Fort Worth) | | T:us-tx, MDB:152 |
| DCTA A-train | DCTA (Remix) | **unclear** | 2027-01-10 | yes | 1/13 | no | DART | | T:us-tx |
| WeGo Star | Nashville WeGo | data request terms | 2027-01-02 | yes | 1/37 | no | isolated | | T:us-tn, MDB:360 |
| Metrolink (Southern California) | SCRRA | **unclear** | 2036-05-01 (feed_info) | yes | 7/7 | no | Amtrak | The calendar may end earlier than feed_info says. | T:us-ca, MDB:96 |
| Caltrain | Caltrain (Trillium) | **unclear** | 2027-01-31 | yes | 5/5 | no | Capitol Corridor (San Jose) | | T:us-ca, MDB:54 |
| ACE | 511 SF Bay | 511 data agreement | 2027-12-31 | yes | 1/1 | **511 token** (MDB mirror needs none) | Amtrak | | MDB:2684 |
| SMART | Trillium (also 511) | 511 data agreement | 2027-01-10 | yes | 1/1 | Trillium copy needs no key | isolated | | TL:f-smart~ca~us, MDB:3222 |
| Sounder | Sound Transit | **unclear** | 2027-03-26 | yes | 2/7 | no | Amtrak Cascades | | T:us-wa, MDB:268 |
| WES Commuter Rail | TriMet | **unclear** | 2027-02-27 | yes | 1/82 | no | isolated | | T:us-or, MDB:247 |
| FrontRunner | UTA | UTA terms of use | 2027-04-10 | yes | 1/92 | no | Amtrak (Salt Lake) | | T:us-ut, MDB:170 |
| RTD commuter rail (A, B, G, N) | RTD Denver | RTD GTFS licence | 2027-01-02 | yes | 4/130 | no | Amtrak (Union Station) | | T:us-co, MDB:178 |
| New Mexico Rail Runner | Rio Metro | **unclear** | 2027-05-31 | yes | 1/10 | no | Amtrak (Albuquerque) | | TL:f-9wh-riometroregionaltransitdistrict |
| Alaska Railroad | Alaska Railroad | **unclear** | 2026-05-01 | **expired** | 7/7 | no | isolated | | TL:f-alaska~railroad~corporation |
| Mis-tagged as type 2: St. Louis MetroLink (light rail), Miami Metrorail (metro), Detroit QLine (streetcar) | agencies | | 2026-12 to 2027-04 | yes | 6 / 1 / 1 | no | | Exclude, or they appear as rail stations. | T:us-mo, T:us-fl, T:us-mi |

Rail not loadable from any feed: NCTD COASTER/SPRINTER (host resets the connection, MDB:3093); TEXRail (Trinity Metro, MDB:2890) and CapMetro Red Line (MDB:150) are tagged type 0, so the loader drops them; Northstar has no route in Metro Transit's feed (MDB:205); Cuyahoga Valley Scenic expired 2019.

### Canada

| Operator(s) | Publisher / host | Licence | Runs until | Current | Rail routes | Key | Connects | Notes | Source |
|---|---|---|---|---|---|---|---|---|---|
| VIA Rail | VIA Rail | VIA developer terms | 2027-03-03 | yes | 18/19 | no | Amtrak (Maple Leaf) | National network incl. Canadian, Ocean, regional lines. | T:ca, MDB:735 |
| GO Transit | Metrolinx | Metrolinx developer terms | 2027-01-01 | yes | 14/88 | no | VIA, UP Express | | T:ca-on, MDB:1993 |
| UP Express | Metrolinx | Metrolinx developer terms | 2027-05-16 | yes | 1/1 | no | GO, VIA | | T:ca-on, MDB:1995 |
| exo trains (Montréal) | exo | CC BY 4.0 (Transitous) | 2027-01-03 | yes | 5/5 | no | VIA (Montréal) | | T:ca-qc, MDB:748 |
| West Coast Express | TransLink | TransLink GTFS terms | 2027-01-03 | yes | 1/238 | no | VIA (Vancouver) | | T:ca-bc, MDB:696 |

Ontario Northland's feed has buses only (TL:f-ontario~northland~ca). No feed was found for the Polar Bear Express, Tshiuetin or Rocky Mountaineer.

## Latin America and Caribbean

| Country | Operator(s) | Publisher / host | Licence | Runs until | Current | Rail routes | Connects | Notes | Source |
|---|---|---|---|---|---|---|---|---|---|
| Mexico | Tren El Insurgente | CDMX SEMOVI (MDB mirror; the original host timed out) | CDMX open data | 2026-12-31 | yes | 1/301 | isolated | Only rail route in the CDMX feed. Tren Suburbano, Tren Maya, Tren Interoceánico: none. 2026-12-15: the train's own service ended on 2025-12-31 (the 2026 date is another route's) and the original host refused connections, so not loaded (#244). | MDB:1830, T:mx |
| Costa Rica | INCOFER | SIMOVI (feeds.simovi.org) | **unclear** | 2027-11-04 | yes | 3/3 | isolated | San José commuter lines. | T:cr, MDB:3635 |
| Brazil | CPTM lines 7–13 | SPTrans | CC BY 4.0 (Transitous) | 2027-06-01 | yes | 7/1,367 | isolated | Bus feed. The Rio feed has no rail type (SuperVia missing); no Trensurb, no long-distance (Vitória–Minas, Carajás). | T:br, MDB:8 |
| Argentina | Trenes Argentinos (AMBA) | Buenos Aires city open data | city portal | 2020-04-30 | **expired** | 27/27 | isolated | No long-distance feed found. | T:ar, MDB:647 |
| Chile | EFE (Santiago services) | DTPM | DTPM terms | 2026-12-31 | yes | 0 | | EFE is in the Santiago feed but has no rail route type (only 0/1/3), so the loader drops it. No national EFE feed. | MDB:3357, T:cl |
| Puerto Rico | Tren Urbano | ATI | **unclear** | 2024-12-31 | **expired** | 1/37 | | Metro anyway. | MDB:tld-319 |

None found: Peru (only the expired Aeroexpreso and the bus feeds; no PeruRail or Ferrocarril Central), Bolivia, Ecuador (Tren Ecuador), Uruguay, Paraguay, Colombia, Venezuela, Panama, Cuba.

## Asia

| Country | Operator(s) | Publisher / host | Licence | Runs until | Current | Rail routes | Key | Connects | Notes | Source |
|---|---|---|---|---|---|---|---|---|---|---|
| China | China Railway (all national trains) | community, GitHub (wensimehrp/chinese-railway-gtfs, data via RailGo-Parser, stations from OSM) | CC BY 4.0 (repo; OSM-derived stations: ODbL) | 2027-02-13 | yes | 11,569 | no | Laos–China Railway | 72 MB, updated daily. One route per train number. | T:cn |
| Laos | Laos–China Railway | laosbustickets.com | **unclear** | 2026-12-05 | yes | 1/1 | no | China (Kunming–Vientiane) | Rolling? Check before use. | MDB:3637 |
| Japan | JR group + ~120 private railways and metros | jbb.ghsq.de | **unclear** | 2027-02-28 | yes | ~174,600 (one route per trip) | no | isolated | 47 MB. The only all-Japan rail feed; includes metros (Tokyo Metro, Osaka Metro). | T:jp |
| Japan | JR East + Kantō private railways (Tobu, Seibu, Keisei, Odakyu, Keio, Tokyu, Keikyu, …) | mkuran.pl | MIT (Transitous) | 2027-11-23 | yes | 139/165 | no | isolated | 21 MB, Tokyo region only. | T:jp |
| Japan | Small private railways: Akechi, Kōnan, Ise, Kumamoto Dentetsu, Yamagata, Kotoden, Toyotetsu Atsumi Line | GTFS-JP repository (gtfs-data.jp) / operators | CC BY 4.0 (Kumamoto: CC0) | 2026-12-28 to 2027-05-04 | yes | 1–6 each | no | JR (through jbb feed) | Mostly duplicates the jbb feed. Yui Rail (monorail) and Toei Nippori-Toneri Liner are also tagged 2. | T:jp, TL:f-aketetsu~akechirailway etc. |
| Japan | ODPT feeds (JR East, Tokyo Metro, Toei and others) | Public Transportation Open Data Center (odpt.org) | ODPT terms | – | not checked | – | **free developer registration** (403 without key) | | Not probed. | TL odpt-gtfs entries |
| South Korea | Korail (KTX, ITX, Saemaeul, Mugunghwa) | mkuran.pl | CC BY 4.0 (Transitous) | 2027-11-01 | yes | 10/10 | no | isolated | 5.5 MB. | T:kr |
| South Korea | National multimodal (KTDB) | Korea Transport DB, via Dropbox | **unclear** (ktdb.go.kr) | 2030-12-31 (placeholder calendar) | yes | 148/26,991 | no | isolated | 211 MB, mostly bus. | T:kr |
| Taiwan | TRA, THSR (inside the national TDX feed) | MOTC TDX, keyless GitHub mirror (jcanizalez/tdx-gtfs-mirror) | Taiwan Open Government Data Licence, attribution (per mirror README / TDX terms) | not checked | release of 2026-11-14 | not checked | TDX original needs a free key | isolated | 468 MB (7.9 GB unpacked, the fare tables still in it). All modes; rail: TRA (973 routes), THSR (238) and the Alishan Forest Railway (11) as type 2, metros as type 1. **Stalled:** checked 2026-12-13, the mirror's daily workflow last ran on 2026-11-14 and its services end on 2026-12-14, so it can't be loaded (#244). | T:tw, TL:f-tdx~tw |
| Thailand | State Railway of Thailand, SRT Red Lines | OTP (namtang national feed) | CC BY 4.0 | 2026-12-31 | yes | 189/2,065 | no | Malaysia (Padang Besar) | 41 MB, mostly bus. | T:th, MDB:1831 |
| Malaysia | KTM Berhad (ETS, Intercity, Komuter) | data.gov.my | CC BY 4.0 (Transitous) | 2026-12-14 | yes | 4/9 | no | Thailand, Singapore (shuttle) | Rolling feed. 5 more routes are type 0. | T:my, MDB:tld-6758 |
| Indonesia | KRL Commuter Line (Jabodetabek) | community, GitHub (open-krl/pipeline) | CC BY 4.0 (repo `LICENSE`, checked 2026-12-15; earlier: none found) | 2026-12-31 | yes | 6/6 | no | isolated | No KAI long-distance feed. | T:id |
| India | Indian Railways (whole network) | community, GitHub (Neo2308/indianrailways-gtfs) | **unclear** | 2026-09-30 | **expired** | 10,594 | no | isolated | Generated Nov 2025, not updated since Aug 2026. Also includes freight and parcel trains. | T:in, MDB:2867 |
| Philippines | PNR + LRT/MRT | LTFRB (MDB mirror) | **unclear** | 2020-06-30 | **expired** | 4/1,717 | no | | | MDB:1106, T:ph |
| Israel | Israel Railways | Ministry of Transport | gov.il GTFS terms | 2026-12-29 | yes | 1,064/7,730 | no | isolated | 168 MB, all modes. Rolling feed. | T:il, MDB:2519 |
| Georgia | Georgian Railway (+ Baku–Tbilisi, Yerevan–Tbilisi) | georailway.com, a volunteer's project (not Georgian Railway's, checked 2026-12-15) | **unclear** | 2027-05-27 | yes | 11/11 | no | Armenia, Azerbaijan (1 train each) | Transitous switched to it on 2026-10-22. | T:ge |
| Georgia | Georgian Railway | jbb.ghsq.de | **unclear** | 2027-06-11 | yes | 32/32 | no | as above | The jbb feed the 2026-10-05 survey listed. | MDB:3108 |
| Armenia | South Caucasus Railway | jbb.ghsq.de | ODbL (Transitous) | 2027-06-13 | yes | 9/9 | no | Georgia | Unchanged since 2026-10-05. | T:am |
| Turkey | TCDD Taşımacılık, İZBAN | Ray Atlası, community, GitHub Pages (ttezer/tr-railways) | ODbL for OSM parts; **no redistribution right** for the timetables (its DATA_LICENSE) | 2026-12-07 | yes | 49/49 | no | Europe via Bulgaria (we load TCDD) | Not better than our `turkey` feed (90 routes, 2026-12-31). | MDB:3646 |

None found (Transitous, MDB, Transitland and a web search): Russia (Moscow Transport feed has bus/tram only; no RZD or MCD), Kazakhstan, Uzbekistan, Turkmenistan, Kyrgyzstan, Mongolia, Azerbaijan (Baku feed is bus only), Iran, Iraq, Saudi Arabia, the Gulf states, Jordan, Pakistan (PakBus has buses only), Bangladesh, Sri Lanka, Myanmar, Vietnam, Cambodia, North Korea. Hong Kong's community feed tags MTR as subway (type 1). Delhi's "Rapid Rail" entry (MDB:3665) holds 2 bus routes only.

## Oceania

| Country / state | Operator(s) | Publisher / host | Licence | Runs until | Current | Rail routes | Key | Connects | Notes | Source |
|---|---|---|---|---|---|---|---|---|---|---|
| Australia, NSW | Sydney Trains, NSW TrainLink (incl. XPT to Melbourne and Brisbane) | Transport for NSW, "complete" feed | CC BY 4.0 | 2027-02-27 | yes | 44/10,226 | **free API key** at source; MDB mirror needs none | VIC, QLD (XPT) | **290 MB**, all modes. The separate Sydney Trains / NSW Trains feeds (also keyed) are much smaller. | T:au-nsw, MDB:2449 |
| Australia, VIC | V/Line regional trains | Transport Victoria (opendata.transport.vic.gov.au) | CC BY 4.0 | 2027-02-28 | yes | 13 (inner zip 1) | no | NSW (via interstate) | **294 MB zip of zips**, one inner GTFS per mode; the URL changes per release (Transitous builds it from the CKAN API). | T:au-vic, MDB:3670 |
| Australia, VIC | Metro Trains Melbourne | same zip, inner zip 2 | CC BY 4.0 | 2027-02-28 | yes | 0 (34 routes are type **400**) | no | V/Line | The loader would need type 400 to keep it. | T:au-vic, MDB:3670 |
| Australia, VIC | interstate train | same zip, inner zip 10 | CC BY 4.0 | 2027-02-28 | yes | 1 (type 102) | no | NSW | Route not identified. | MDB:3670 |
| Australia, QLD | Queensland Rail City network | Translink SEQ | CC BY 4.0 | 2027-01-28 | yes | 81/1,927 | no | NSW (no through service in feed) | 57 MB. No feed for QR Travel long-distance trains. | T:au-qld, MDB:3048 |
| Australia, WA | Transperth trains, Transwa | Transperth | Transperth data terms | 2027-02-22 | yes | 12/419 | no | isolated | 28 MB. | T:au-wa, MDB:1086 |
| Australia, SA | Adelaide Metro trains | Adelaide Metro (MDB mirror) | **unclear** | 2027-04-09 | yes | 11/688 | no | isolated | 17 MB. | T:au-sa, MDB:660 |
| New Zealand | Auckland Metro trains, Te Huia | Auckland Transport | CC BY 4.0 | 2027-02-07 | yes | 4/218 | no | Hamilton (Te Huia) | 32 MB. | T:nz-auk, MDB:1029 |
| New Zealand | Metlink trains (Wellington, Wairarapa, Capital Connection) | Metlink | CC BY 4.0 | 2027-01-30 | yes | 5/245 | no | isolated | 13 MB. | T:nz-wgn, MDB:1132 |
| New Zealand | Te Huia | Waikato Regional Council (Busit) | **unclear** | 2027-05-09 | yes | 1/39 | no | Auckland | Duplicates the AT feed. | T:nz-wko, MDB:tld-6738 |
| New Zealand | TranzAlpine (InterCity) | MDB mirror | **unclear** | 2020-07-18 | **expired** | 2/261 | no | | No current KiwiRail Great Journeys feed. | MDB:1144 |

Tasmania, NT and ACT have no mainline passenger rail in their feeds. No feed was found for Journey Beyond (The Ghan, Indian Pacific, Overland).

## Africa

| Country | Operator(s) | Publisher / host | Licence | Runs until | Current | Rail routes | Connects | Notes | Source |
|---|---|---|---|---|---|---|---|---|---|
| Morocco | ONCF (Al Boraq, Al Atlas, TNR) + Supratours coaches | community, GitHub (orhazal/oncf-gtfs-unofficial) | ODbL (Transitous; the repo states none) | 2028-08-18 (generated two years ahead) | yes | 31/64 | isolated | Proof of concept built from published timetables. | T:ma |
| Morocco | ONCF | community, GitHub (MDB mirror) | ODbL (MDB) | 2025-12-31 | **expired** | 9/9 | | Older feed. | MDB:3049 |
| Algeria | SNTF | MDB mirror | **unclear** | 2019-10-01 | **expired** | 11/11 | | | T:dz, MDB:1199 |
| Tunisia | SNCFT main lines and suburban | MDB mirror | **unclear** | 2021-06-30 | **expired** | 53/53 | | | T:tn, MDB:1016 |

None found: Egypt (only the Cairo Metro, type 1), South Africa (no Metrorail, Gautrain or Shosholoza Meyl), Kenya (no SGR), Tanzania, Ethiopia–Djibouti, Nigeria, Senegal (TER Dakar), Ghana, Zambia/TAZARA, Namibia, Botswana.

## No open GTFS found

Countries with regular passenger rail where none of the three catalogues lists a usable feed, and a web search found none:

- **Europe:** Albania, Belarus, Russia (only city buses/trams). For Azerbaijan, only the Baku–Tbilisi train in Georgia's feed.
- **Asia:** Kazakhstan, Uzbekistan, Turkmenistan, Kyrgyzstan, Tajikistan, Mongolia, Iran, Iraq, Syria, Saudi Arabia, Jordan, Pakistan, Bangladesh, Sri Lanka, Nepal, Myanmar, Vietnam, Cambodia, North Korea. India's community feed has expired.
- **Africa:** Egypt, South Africa, Kenya, Tanzania, Ethiopia, Djibouti, Nigeria, Senegal, Ghana, Sudan, Zambia, Zimbabwe, Mozambique, Angola, Namibia, Botswana, Cameroon, DR Congo. Algeria and Tunisia only have expired feeds.
- **Americas:** Argentina (current), Bolivia, Peru, Ecuador, Uruguay, Paraguay, Colombia, Venezuela, Cuba, Panama. Mexico has only the Tren El Insurgente.
- **Behind registration (feed exists):** Japan's ODPT, Taiwan's TDX (keyless mirror exists), Transport for NSW (MDB mirror exists), 511 SF Bay (other copies exist).

## Europe: re-check of the gaps (2026-10-05 → 2026-11-29)

| Item | Status on 2026-10-05 | Now | Licence | Runs until | Source |
|---|---|---|---|---|---|
| Albania | no GTFS | **unchanged**: Tirana, Vlorë and ShowMeBus feeds are bus only | | | T:al |
| Belarus | no GTFS | **unchanged**: no Transitous file, no MDB entry | | | MDB |
| Bosnia and Herzegovina | dropped (expired, no licence) | **changed**: the ŽFBiH rehost (hoermalmeister.github.io) is current again and Transitous has listed it with a licence since 2026-11-20. 46 routes: ŽFBiH 34, ŽRS 12. | **CC BY-NC-SA 4.0** (non-commercial) | 2027-03-21 | T:ba |
| Moldova (loaded, listed as unclear) | | The same rehost states a licence for CFM: **CC BY-NC-SA 4.0**. 10 routes incl. Chișinău–Iași/București/Kyiv. | CC BY-NC-SA 4.0 | 2027-03-19 | T:md |
| Russia | not checked | none: Moscow Transport (bus, tram) and St Petersburg metro (expired) only | | | T:ru, MDB:3226 |
| FEVE (Spain) | expired 2026-05-13 | **unchanged**: MDB mirror still ends 2026-05-13; the NAP original needs a login; data.renfe.com timed out | CC BY 4.0 | 2026-05-13 | T:es, MDB:2717 |
| Ferrovia Circumetnea | expired (MDB mirror) | **changed**: new community feed (it.mangonese.dev), built from Circumetnea's own GTFS publication. 1 rail route ("SUPERFICIE") + buses + metro. | **unclear** (publisher page: circumetnea.it GTFS page) | 2028-02-28 (feed_info) | T:it |
| Optima Express | until 2026-11-13 | **extended**: GitHub (jonaes/gtfs) | CC0 | 2027-03-13 | T:eu |
| PKP Intercity to Germany | until 2026-11-02 | still rolling (kasmar00 GitHub Pages, now to ~2026-12-28). Transitous dropped it on 2026-11-28 in favour of the Polish Trains feed (gtfs.kasznia.net, 327 MB, 166 rail routes, CC BY 4.0, to 2026-12-27), which includes PKP Intercity. | **unclear** / CC BY 4.0 | 2026-12-28 | T:pl (old snapshot) |
| FlixTrain | 3 routes inside FlixBus feed | **unchanged**: FLX10, FLX20, FLX30 in the 33 MB FlixBus EU feed (also on data.gouv.fr) | ODbL (data.gouv.fr) | 2027-05-23 | T:eu, T:fr, MDB:tdg-11681 |
| ARST (Sardinia) | until 2026-12-31 | **unchanged**: 4 rail routes in a bus feed | **unclear** | 2026-12-31 | T:it, MDB:895 |
| Trentino Trasporti (Trento–Malè) | until 2027-06-25 | **unchanged**: 1 rail route. Also via the BusOne proxy. | CC BY 2.5 (Transitland) / BusOne terms | 2027-06-25 | T:it, MDB:3582, TL:f-u0p-trentinotrasportieserciziospa |
| SFM Mallorca | until 2036-12-31 | now ends **2027-05-27**; 3 rail routes T1–T3 (metro M1 is type 1) | CC BY 4.0 (TIB) | 2027-05-27 | T:es, MDB:2141 |
| Polish narrow gauge | 21 lines | **unchanged**: 21 lines (kasznia). New: Żuławska Kolej Dojazdowa (Lach-anonym GitHub, MIT, to 2026-12-12) and Kolej Pleszewska (GitHub, CC BY 4.0, to 2026-12-11) | CC BY 4.0 | 2026-12-31 | T:pl |
| Renfe France | empty calendar | **changed**: now has 10 AVE routes with service until 2027-01-24 | Etalab 2.0 | 2027-01-24 | MDB:tdg-82386 |
| Iryo | "No GTFS published" | **changed**: community feed (deryclem.github.io, same author as our North Macedonia feed), 14 routes, updated 2026-11-05 | **unclear** | 2027-12-11 | MDB:3645 |

**New European rail feeds since 2026-10-05** (not duplicates of what we load, unless noted)

| Country | Operator(s) | Publisher / host | Licence | Runs until | Rail routes | Notes | Source |
|---|---|---|---|---|---|---|---|
| Great Britain | All National Rail operators | planarnetwork gb-transit (GitHub release, rebuilt nightly from RDG's DTD) | RDG Rail Settlement Plan data licence + NRE Knowledgebase licence (per its page) | 2027-02-28 | 37 + 23 replacement-bus (714) | **27 MB national-rail-only zip** instead of the 970 MB Aubin file we load. Transitous removed Aubin on 2026-11-18 and uses this. | T:gb |
| Hungary | MÁV, GYSEV (two feeds) | jbb.ghsq.de (OTP export) | **unclear** | 2027-05-23 | 553 / 62 | No login needed, unlike MÁV's official feed, and runs past the timetable change. | T:hu |
| France | Transdev Rail Sud Intermétropole (Marseille–Toulon–Nice) | data.gouv.fr | Etalab 2.0 | 2027-06-11 | 1/1 | Run by Transdev since mid-2025; check whether the SNCF feed still has it. | MDB:tdg-83448 |
| France | ZOU! TER Provence-Alpes-Côte d'Azur | Région Sud, data.gouv.fr | Etalab 2.0 | 2027-05-27 | 29/41 | Likely duplicates SNCF's TER. | T:fr |
| Slovakia | ŽSR (all operators) | data.slovensko.sk, official | CC BY 1.0 (Transitous) | not checked | not checked | The portal returns an HTML page to scripts. Edition of 2026-10-05. | T:sk |
| Slovakia | Detská železnica Košice | gtfs.sk mirror | CC BY 4.0 | 2026-11-21 (**expired**) | 1/1 | Children's railway, seasonal. | T:sk |
| North Macedonia | MŽT, official | MDB mirror (Transitous switched to it on 2026-11-14) | **unclear** | 2027-12-11 | 5/5 | Official alternative to the community feed we load. | T:mk, MDB:3461 |
| Bulgaria | BDŽ, official | Bulgarian NAP (sipbg.gov.bg) | **unclear** | 2026-11-15 (**expired**) | 5/5 | Inactive in MDB. | MDB:3614 |
| Italy | Trenitalia (all), SAD/STA South Tyrol, Italo | BusOne proxy (proxy.busone.app) | BusOne terms | 2027-12-11 / 2026-12-12 / 2027-06-12 | 2,775 / 176 / 322 | Duplicates our Trenitalia and Italo feeds; STA may add SAD trains. | MDB:3569, MDB:3573, MDB:3571 |
| Belgium | SNCB + Eurostar + others | data.gtfs.be national feed | **unclear** | 2027-12-11 | 786/3,853 | 180 MB. Duplicates `belgien`. | MDB:3685 |
| Poland | Koleje Śląskie, Koleje Małopolskie, ŁKA, Koleje Wielkopolskie, WKD (official) | operators | CC0 (TL) / **unclear** | 2026-12 to 2027-12 | 215 / 8 / 131 / 1 / 1 | Duplicates the national Polish feed. | MDB:3122, MDB:1908, TL:f-u3j-lodzka~kolej~aglomeracyjna, TL:f-u3k-koleje~wielkopolskie |
| Turkey | TCDD | Ray Atlası (see Asia) | no redistribution right | 2026-12-07 | 49 | Not better than `turkey`. | MDB:3646 |

## Best additions (prioritised)

Ranked by: current, clear licence, real rail coverage, size.

1. **Great Britain: planarnetwork gb-transit national-rail-only** (27 MB, nightly, to 2027-02-28). Replaces our 970 MB Aubin file, which Transitous has dropped. Licence: RDG/NRE terms, as now.
2. **China Railway** (CC BY 4.0, 72 MB, 11,569 trains, daily). The whole national network, plus the Laos–China Railway (unclear licence, 9 kB) linked at Vientiane.
3. **USA + Canada core: Amtrak + VIA Rail** (19 MB + 1 MB). Then the commuter feeds that connect at Amtrak stations: Metro-North, LIRR, NJ Transit, SEPTA (MDB mirror), MBTA, MARC, VRE, Metra, South Shore, GO, exo, Metrolink, Caltrain, Capitol Corridor. All are small; licences are agency terms (several unclear).
4. **Japan: jbb all-Japan rail** (47 MB, to 2027-02-28). The only national feed, but its licence is unclear and it includes metros. mkuran's Tokyo rail (MIT, 21 MB) is the clean-licence subset.
5. **Hungary: jbb MÁV + GYSEV OTP export**. No login, runs to 2027-05-23, past the 2026-12-12 calendar end of the official feed. Licence unclear.
6. **Thailand SRT (namtang, CC BY 4.0) + Malaysia KTMB (CC BY 4.0)**. They connect at Padang Besar. 41 MB (mostly bus) + 46 kB.
7. **South Korea: Korail** (mkuran, CC BY 4.0, 5.5 MB, to 2027-11-01).
8. **Australia + NZ (all CC BY 4.0):** Transport for NSW (via MDB mirror; 290 MB, so needs size care), V/Line from Transport Victoria (zip of zips), Queensland Rail SEQ, Auckland, Wellington. Metro Melbourne needs route type 400.
9. **Israel Railways** (MOT, 168 MB national feed, 1,064 rail routes). Isolated network; needs size care.
10. **Iryo + Renfe France + Transdev Rail Sud** (small, current): fills the Spanish high-speed gap and two French gaps. Iryo's licence is unclear; the other two are Etalab 2.0.

Licence warnings: the Bosnia and Moldova rehosts are CC BY-NC-SA 4.0. Moldova is loaded today and its licence is listed as unclear in `gtfs-sources.md`. Ray Atlası (Turkey) grants no right to redistribute its timetables.

## Not verified

- Taiwan TDX mirror (468 MB) and Transport for NSW and Victoria contents beyond the probed inner zips: rail routes for Taiwan are as the mirror's README states.
- Japan ODPT feeds (developer registration), Slovakia's ŽSR portal (returns HTML to scripts), FEVE at the Spanish NAP (login), NCTD COASTER (connection reset), the CDMX original host (timeout).
- Whether the US agency feeds' terms allow public redistribution: most give only an agency developer-terms page, and several (Amtrak, Metrolink, Caltrain, MARC, VRE, Brightline) name none.
- `feed_end_date` values far ahead (Metrolink 2036, South Shore 2030, KTDB 2030, ONCF 2028) were not checked against the calendars.
