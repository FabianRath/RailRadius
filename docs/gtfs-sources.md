# GTFS sources

Where the zips in `backend/data/gtfs/` come from. Name each download `gtfs_<country>.zip`. The About dialog's Sources tab credits every feed (`frontend/index.html`): keep it in sync when a feed or its licence changes.

The download URL of every feed with a direct download is in `backend/config/gtfs-feeds.txt`, which the update center (admin panel → Feeds) downloads from; the table names that feed. A feed can list fallback URLs there, which are tried in order when one fails or is rejected. That file is kept out of git so the download URLs aren't published: this page names publishers, portals and licences, never a download URL or file path.

## Primary

| Country | Source |
|---|---|
| Germany | https://gtfs.de/en/feeds/ |

## Per country

Feeds in backticks are in `gtfs-feeds.txt`. Rail routes, dates and operators were checked on 2026-10-05 (see "Survey" below), the sources again on 2026-10-06. Status `–`: not loaded (no direct download, or waiting for a decision). Missing countries and the rehost licences were checked again on 2026-12-09.

| Status | Country | Feed or source | Licence | Notes |
|---|---|---|---|---|
| L | Australia | `adelaide-metro` | CC BY 4.0 | Adelaide Metro's 11 train lines, from its own download (#244). Its developer page (adelaidemetro.com.au/developer-info, checked 2026-12-15): "Our data feeds are free to use under the Creative Commons License", with the credit "Adelaide Metro – Department for Infrastructure and Transport, South Australia", which the Sources tab gives as written. The trams (type 0) stay out. Not joined to the other states: the Overland's Adelaide terminal (Parklands, Keswick) lies 640 m from Adelaide Showground, beyond the merge distance, and no train links them. |
| L | Australia | `tfnsw` | CC BY 4.0 ⁵ | Transport for NSW "Timetables Complete GTFS" (#244): Sydney Trains, the intercity lines and NSW TrainLink's regional trains (XPT to Melbourne and Brisbane, Xplorers to Canberra, Griffith, Armidale, Moree and Broken Hill). 303 MB of all modes, from the Mobility Database mirror (mdb-2449), since TfNSW's own page needs a login (⁵). Sydney Metro (type 401) stays out. The XPT stations merge with V/Line's (Albury, Southern Cross) and Translink's (Roma Street) by name and distance. |
| L | Australia | `translink-seq` | CC BY 4.0 | Translink South East Queensland: the Queensland Rail City network (Brisbane, Gold Coast, Sunshine Coast to Gympie North) (#244). Translink's open-data page (checked 2026-12-15): "Our data is licensed under a Creative Commons Attribution 4.0 International License", "Authentication is not required to use the feed"; its terms apply on use and ask for approval to use the Translink logo, which RailRadius doesn't show. The G:link tram (type 0) stays out. Queensland Rail's long-distance trains have no feed. |
| L | Australia | `victoria` | CC BY 4.0 | Transport Victoria's GTFS Schedule (opendata.transport.vic.gov.au/dataset/gtfs-schedule, CC BY 4.0, checked 2026-12-15; fallback: the Mobility Database mirror mdb-3670), a 295 MB zip with a GTFS zip per mode (#244). The update center unpacks the parts with rail routes (`FeedBundle`) into `gtfs_victoria.1.zip` (V/Line regional trains), `gtfs_victoria.2.zip` (Metro Trains Melbourne) and `gtfs_victoria.10.zip` (interstate: the Overland, Melbourne–Adelaide); trams, buses, coaches and SkyBus have none. The release of 2026-12-11 runs to 2027-03-14. The metro lines are type 400, which `route-types.txt` makes 109; the feed files a "Replacement Bus" route for each line under the same type (1,610 trips, stops whose parent is the rail station), dropped by a `route` rule in `not-rail.txt`. The resource URL has changed between releases before (Mobility Database mdb-3340 → mdb-3670); if it stops working, take the new one from the dataset page. |
| – | Australia | | **not checked** | Transperth trains and Transwa (Mobility Database mdb-1086). Transperth's Spatial Data Access page refused connections from here on 2026-12-15, so its terms could not be read; a search snippet describes an agreement PTA may revoke and bars use of its trademarks. Not loaded; its network is isolated anyway. |
| L | Austria | `austria` | CC BY 4.0 | ÖBB's own feed (ÖBB, Montafonerbahn, CAT). The file name carries the timetable year, so the URL changes every December. Private railways (WESTbahn, GKB, Stern & Hafferl, Salzburger Lokalbahn, Zillertalbahn, NÖVOG) are only in the Verkehrsverbünde feeds at https://data.mobilitaetsverbuende.at/de/data-sets, which need a free login. |
| L | Belgium | `belgien` | CC BY 4.0 | NMBS-SNCB via the Belgian Mobility Open Data Portal (https://data.belgianmobility.io, anonymous tier: 100 requests/day, 10/minute). Terms (https://data.belgianmobility.io/en/terms.html, effective 2026-01-01): CC BY 4.0 with each operator as licensor; credit "Source: NMBS-SNCB – Open Data – <date of dataset update>", or for modified data "Contains data originally published by NMBS-SNCB, modified by <user>". Replaced SNCB's HAFAS download (2026-11-24), whose licence banned redistributing the raw data. Saved as `gtfs_belgien.zip`. Fallbacks: iRail and a second mirror (same data, from the old source). |
| – | Bosnia and Herzegovina | | CC BY-NC-SA 4.0 ³ | ŽFBiH and ŽRS (Republika Srpska), volunteer rehost by Petr Novák. Dropped on 2026-11-25 (#6): it ended on 2025-12-13 and had no licence then. Since 2026-11-20 the rehost is current again (updated 2026-12-09, runs until 2027-03-21, 46 routes) and states a non-commercial licence; Transitous loads it. Not in `gtfs-feeds.txt` until the licence is accepted (³). No other source found (Transitous, Mobility Database, Transitland, transitpdf searched). The expired `gtfs_bosnia.zip` was still in the dev GTFS directory and among the inputs of the 2026-11-29 store: delete it, or the loader keeps loading it. |
| L | Bulgaria | `bulgaria` | **unclear** (fallback: CC BY 4.0) | BDŽ (jbb also has the CFR and TCDD trains into Bulgaria). The fallback has BDŽ alone, 30 days ahead, and is a third of jbb's size, so the size check only accepts it when no zip is there. |
| L | Canada | `exo` | CC BY ⁶ | exo's trains (Vaudreuil–Hudson, Saint-Jérôme, Mont-Saint-Hilaire, Candiac, Mascouche) around Montréal; exo's open-data page states "CC-BY" (no version), linking Données Québec's licence. Rolling calendar of about five weeks. (#244) |
| L | Canada | `go-transit` | Metrolinx Access and Use Agreement | GO Transit trains (its buses are dropped by the rail filter). The agreement, accepted by downloading, grants a non-exclusive licence to use, reproduce and redistribute, and requires the legend "Data used in this product or service is provided with the permission of Metrolinx." prominently displayed (in the Sources tab). (#244) |
| L | Canada | `up-express` | Metrolinx Access and Use Agreement | UP Express, Union – Pearson Airport. Same agreement and legend as GO. (#244) |
| L | Canada | `via-rail` | OGL-Canada 2.0 | VIA Rail, the national network (Corridor, Canadian, Ocean, regional lines to Churchill, Prince Rupert, Senneterre, Jonquière, White River), from VIA's developer page, which states that downloading the GTFS binds to the Open Government Licence – Canada 2.0 (#244). 1 MB; its Air Connect bus is dropped by the rail filter. Weekly patterns with calendars open to 2030. Its Maple Leaf (Toronto – New York) runs to the border only; Amtrak's feed has the whole train. |
| L | Canada | `west-coast-express` | TransLink GTFS terms | West Coast Express, from TransLink's whole feed (SkyTrain is type 1, buses and SeaBus are dropped). The terms, deemed accepted by use, grant a limited licence to use, reproduce and redistribute, and require the legend "Route and arrival data used in this product or service is provided by permission of TransLink. …" (in the Sources tab); TransLink may ask who uses the data. (#244) |
| L | China | `china` | CC BY 4.0 (station positions from OSM: ODbL) | China Railway, all national trains, compiled by Jeremy Gao (wensimehrp/chinese-railway-gtfs, GitHub release, updated daily). The first feed outside Europe (#202). Names are Chinese with English and pinyin in `translations.txt`; stations show the English one, which is pinyin written together ("Beijingnan", "Wanxiang" for Vientiane, "Hkwestkowloon"); 61 stops have none and keep their Chinese name. Reaches Hong Kong West Kowloon (outside Natural Earth's coastline, so no country) and Laos (Boten–Vientiane). |
| L | Croatia | `croatia` | CC0 ² | HŽPP's own download. HŽPP's older download link and the transitpdf copy stop at 2025-12-14. The promet-info.hr national feed needs a fee. |
| L | Czechia | `czechia` | CC0 | Whole national rail timetable, converted from the official CZPTT data by volunteers (used by Transitous). |
| L | Denmark | `denmark` | CC BY 4.0 | Rejseplanen. |
| L | Estonia | `estonia` | CC0 | Elron, the only rail operator (Elron's own feed, 1 MB). Fallback: the national unified feed (49 MB, same rail trips plus all buses; also on the Mobility Database mirror). The old peatus.ee download now returns an HTML page. Downloaded by hand on 2026-10-07 (valid until 2026-12-31): the update center rejects a zip under half the size of the current one, so it would not replace the 20 MB unified zip with Elron's. |
| L | Finland | `finland` | CC BY 4.0 | VR + HSL commuter rail (Fintraffic). Needs header `Accept-Encoding: gzip` (else HTTP 406); send `Digitraffic-User: <app name>`. The fallback drops the heritage railways. busmaps' `fintraffic` feed has no rail routes; their `trains-fin` is request-only. |
| L | France | `france` | ODbL | SNCF Voyageurs: TGV INOUI, OUIGO, Intercités and every region's TER in one feed. The previous URL now serves a feed without rail routes. |
| L | Germany | `germany` | CC BY 4.0 | DELFI, the source of our `gtfs_germany.zip` (route IDs like `de:vgn:…`). Mirror refreshed 2026-09-29, 470 MB. Has train numbers (`trip_short_name`, zero-padded: `002310`) and headsigns, but no train category: DB Fernverkehr routes are named by line only (`33`), and only `route_type` tells ICE (101) from IC/EC (102). Transitous derives the category from that, see below. |
| L | Great Britain | `great-britain` | NRE terms ¹ | All National Rail operators (aubin.app, used by Transitous). 970 MB because it includes every bus; it groups each operator's trains into one route. |
| L | Greece | `greece` | **unclear** | Hellenic Train (jbb, also has ferries). Fallback, also jbb: Hellenic Train alone, 30 days ahead, under half the size (size check rejects it while a zip is there). The transitpdf copy is from 2019. |
| L | Hungary | `hungary` | MÁV terms ¹ | MÁV, GYSEV and the Budapest Children's Railway, MÁV's official feed (6.5 MB, updated daily). Needs HTTP Basic auth with a free account from https://www.mavcsoport.hu/gtfs-igenybejelento (granted 2026-10-07): set `railradius.feeds.auth.hungary` locally (see ARCHITECTURE.md → config). Its TLS root (Microsec e-Szigno) is not in the JDK, so it is in `feed-roots.pem`. Calendar ends with the timetable year (2026-12-12), although `feed_info` says 2027-04-07. The transitpdf copy ended on 2025-11-23 and its host is gone. gtfs.menetbrand.com and gtfs.kti.hu have only Hungarian buses; BKK's feed has only the Budapest HÉV. |
| L | Ireland | `ireland` | CC BY 4.0 | Iarnród Éireann, official (Transport for Ireland). Includes the Dublin–Belfast Enterprise. |
| L | Italy | `italy` | CC BY 4.0 | Trenitalia including all regional trains, community conversion of the official NeTEx (CC BY 4.0), updated weekly. The regional Trenitalia feeds (Piemonte, Liguria, Toscana, Sardegna) add nothing. Other Italian operators: see Survey. |
| L | Italy | `italy-cotral` | **unclear** | Cotral's railways Roma–Viterbo and Roma–Lido. Saved as `gtfs_italy-cotral.zip`. Its "Viterbo" is a separate station from Trenitalia's Viterbo Porta Fiorentina. |
| L | Italy | `italy-eav` | IODL 2.0 | EAV (Circumvesuviana, Cumana, Circumflegrea around Naples; also has buses, which the rail filter drops). Licence: Italian Open Data Licence 2.0 (attribution), stated on https://www.eavsrl.it/open-data/. Its "Napoli P. Garibaldi" is a separate station from Napoli Centrale. |
| L | Italy | `italy-italo` | CC BY 4.0 | Italo high-speed (also has ItaloBus routes, which the rail filter drops). Saved as `gtfs_italy-italo.zip`. |
| L | Italy | `italy-trenord` | CC BY 4.0 | Trenord (Lombardy, incl. Malpensa Express and the lines to Chiasso and Tirano), official (Regione Lombardia). Saved as `gtfs_italy-trenord.zip`. |
| L | Japan | `japan` | **unclear** | JR (as one agency, with all Shinkansen) and 128 private railways, metros and tram companies, compiled by Jonah Brüchert (jbb, 47 MB; no licence or source given in the feed). The only all-Japan rail feed (#244); mkuran's Tokyo feed (MIT) covers Kantō only and has no Shinkansen. One route and one service per trip (174,742), one stop per station shared by every operator, English names in `translations.txt`. Every route is type 106 (101 Shinkansen, 103 limited expresses), metros, trams, monorails and people movers too, and their trains run through onto railways as one trip, so `not-rail.txt` cuts trips at their stations (`stop` rules) and between rail stations they link (`edge` rules) instead of dropping agencies. Missing: Shinano, Echigo Tokimeki, Ainokaze, IR Ishikawa, Hapi-line, Aoimori, Hisatsu Orange, Hokuetsu, Chizu, Abukuma and Ise railways, Hakone Tozan. |
| L | Kosovo | `kosovo` | CC BY-NC-SA 4.0 ³ | Trainkos, volunteer rehost by Petr Novák. |
| L | Latvia | `latvia` | CC0 | Vivi. Its server answers HTTP 403 to Java's default User-Agent, so `gtfs-feeds.txt` sends its own. |
| L | Lithuania | `lithuania` | CC BY 4.0 | LTG Link rail, from the national feed of LTSA (Lithuanian Transport Safety Administration, https://www.visimarsrutai.lt/gtfs/; dataset on data.gov.lt). 72 MB, mostly buses, which the rail filter drops; 73 rail routes on 2026-10-25. Replaced jbb's LTG Link feed, a scrape of ÖBB's journey planner with no licence (#6). The public-transport.earth feed for Lithuania has bus, ferry and trolleybus only. |
| L | Luxembourg | `luxembourg` | CC BY 4.0 | CFL. |
| L | Malaysia | `malaysia` | CC BY 4.0 | KTMB (ETS, Intercity, Komuter, Shuttle Selatan, and the Shuttle Tebrau to Singapore's Woodlands), published by data.gov.my, whose GTFS page states the licence (#244). 46 kB, rail only. KTMB's own names, in capitals (title-cased by the loader). Its five Komuter routes are type 0 (tram), so `route-types.txt` makes them 109. Republished on a rolling basis: each release runs about four months. |
| L | Moldova | `moldova` | CC BY-NC-SA 4.0 ³ | CFM, volunteer rehost by Petr Novák. Includes Chișinău–Iași/București/Kyiv. |
| L | Montenegro | `montenegro` | ODbL | ŽPCG. |
| L | Netherlands | `netherlands` | CC0 | NS, Arriva, Keolis and others (OVapi). |
| L | New Zealand | `auckland` | CC BY 4.0 | Auckland Transport: AT Metro's four lines and Te Huia to Hamilton (Waikato Regional Council's train, in AT's feed) (#244). AT's GTFS page (checked 2026-12-15): "This work is licensed under a Creative Commons Attribution 4.0 International License", with a direct download. |
| L | New Zealand | `metlink` | CC BY 4.0 ⁶ | Metlink (Greater Wellington Regional Council): the Kāpiti, Hutt Valley, Melling, Johnsonville and Wairarapa lines (#244). The Capital Connection to Palmerston North is not in the feed. |
| L | North Macedonia | `northmacedonia` | CC0 | MŽT, community feed from the public timetable (github.com/deryclem/gtfs-north-macedonia; fallback: the Mobility Database mirror). Stop names in Cyrillic, Latin ones in `translations.txt`. The previous volunteer rehost deleted its feed on 2026-11-20. |
| L | Northern Ireland | `northern-ireland` | **unclear** (URL: CC BY 4.0) | Translink NI Railways. The zip on disk, `gtfs_northern-ireland.zip` (GTFS.pro copy from transitpdf, 2026-07-27, downloaded on 2026-10-05), has NI Railways trains until 2027-01-31 but can't be refreshed: transitpdf is gone, and Translink publishes rail timetables only as TransXChange (https://www.opendatani.gov.uk/dataset/nir20160126v2, monthly, OGL). `gtfs-feeds.txt` now lists Transport for Ireland's Northern Ireland feed (NTA, CC BY 4.0, https://data.gov.ie/dataset/nta-gtfs; same publisher as `ireland`), but it isn't loaded yet (#1). Checked 2026-11-26: 33 MB, updated daily, mostly Translink buses; 6 rail routes and 1,134 rail trips (NI Railways and the Enterprise), but its NI Railways trains ended on 2026-12-13 and its Enterprise on 2026-12-01. Loaded next to `ireland`, the border and Enterprise stations merge (Belfast Grand Central, Lisburn, Lurgan, Portadown, Newry, Dundalk, Drogheda, Connolly), Adelaide and Antrim come as one stop per platform with no parent station, merged into one station since #77, and Belfast is named "Grand Central Station", found by "Belfast" since #78. The Irish Rail feed has the Dublin–Belfast Enterprise. |
| L | Norway | `norway` | NLOD 2.0 | Entur national feed (Vy, SJ, Go-Ahead, Flytoget). |
| L | Poland | `poland` | CC BY 4.0 | All rail operators incl. PKP Intercity (mkuran.pl). Fallback: a mirror of the same feed. The same mirror has a PKP Intercity-only feed. |
| L | Portugal | `portugal` | NAP terms ¹ | CP. Enhanced variant with platforms and shapes: https://github.com/joaodcp/cp-gtfs-enhanced. |
| L | Portugal | `portugal-fertagus` | CC BY 4.0 | Fertagus (Lisbon–Setúbal); CC BY 4.0 per its Portuguese NAP record 185. Java accepts the server's certificate (Python doesn't). |
| L | Romania | `romania` | OGL-ROU 1.0 | CFR Călători and the private operators. |
| L | Serbia | `serbia` | **unclear** | Srbijavoz. Fallback: the generator's own GitLab package (same file as jbb). |
| L | Slovakia | `slovakia` | **unclear** | ZSSK, Leo Express, RegioJet. jbb's Slovak feed is an HTML page, not a feed. |
| L | Slovenia | `slovenia` | CC BY-SA 4.0 | SŽ. The national access point needs a login. |
| L | South Korea | `south-korea` | CC BY 4.0 | Korail (KTX, ITX, Saemaeul, Mugunghwa, Nuriro), compiled by Mikołaj Kuranowski (mkuran.pl), from Korail's timetables (#244). 5.5 MB, rail only, one year of service from each release. Names are Korean with English in `translations.txt`. Not in it: SRT (SR Corporation's high-speed trains from Suseo), AREX and the Seoul metropolitan lines Korail runs as metro. |
| L | Spain | `spain` | CC BY 4.0 | Renfe high-speed, long and medium distance. |
| L | Spain | `spain-cercanias` | CC BY 4.0 | Renfe Cercanías (commuter). Saved as `gtfs_spain-cercanias.zip`. The NAP download needs a login (HTTP 401). |
| L | Spain | `spain-euskotren` | CC BY 4.0 | Euskotren (Basque Country). From the Mobility Database mirror, because the NAP original needs a login. |
| L | Spain | `spain-fgc` | CC BY 4.0 | FGC (Catalan railways around Barcelona and to Montserrat). |
| L | Spain | `spain-ouigo` | Spanish NAP licence ¹ | OUIGO España high speed. From the Mobility Database mirror. Station names are in capitals without accents. |
| L | Sweden | `sweden` | CC0 | Samtrafiken national feed, all operators. |
| L | Switzerland | `switzerland` | opentransportdata.swiss terms | opentransportdata.swiss, all operators. |
| L | Thailand | `thailand` | CC BY (Creative Commons CC-BY, stated on OTP's Open Data page) | The Airport Rail Link and the Red Lines (SRTET) only, from the national feed of all modes of OTP, the Office of Transport and Traffic Policy and Planning (namtang.otp.go.th; fallback: the Mobility Database mirror) (#244). 41 MB, mostly buses and boats, which the rail filter drops; BTS and MRT (types 0 and 1) stay out. **SRT is left out** (`placeholder-trips.txt`): its times are made up. 20 expresses run at one minute per stop (Bangkok–Chiang Mai in 7 minutes; the loader would drop these anyway), its long-distance trains end at Nakhon Pathom, and its suburban trains run about twice as fast as SRT's timetables (Thon Buri–Phrong Madua, 54 km in 27 minutes). Every name is "Thai;English" in one field, and stop names start with "SRT" or "ARL", so `two-language-names.txt` splits them. The Red Lines are type 0 (`route-types.txt` makes them 109); they and the Airport Rail Link run at headways (`frequencies.txt`). Its calendars run 2023-01-01 to 2026-12-31. |
| L | Turkey | `turkey` | MIT ¹ | TCDD. |
| L | Ukraine | `ukraine` | **unclear** | Ukrzaliznytsia. |
| L | United States | `amtrak` | **unclear** ⁴ | Amtrak, the national network, with the Maple Leaf to Toronto, the Cascades to Vancouver, Shore Line East and MARC trips (#244). 19 MB; its Thruway buses are dropped by the rail filter. Station names end in "Amtrak Station". Newark Airport's stop lies in a parking garage, moved to the station by `station-overrides.txt`. A third-party fixer used by Transitous says Shore Line East's times are wrong; they look plausible (New Haven – Old Saybrook in 35–40 min), so they stay. |
| L | United States | `brightline` | **unclear** ⁵ | Brightline, Miami – Orlando. (#244) |
| L | United States | `caltrain` | **unclear** ⁵ | Caltrain, San Francisco – San José – Gilroy (Trillium-hosted). Caltrain's website terms allow personal, non-commercial use and don't mention GTFS. (#244) |
| L | United States | `capitol-corridor` | Capitol Corridor GTFS terms | Capitol Corridor, Auburn – Sacramento – San José. "By downloading or using Capitol Corridor GTFS data, you agree to our Terms of Use": data as is, CCJPA keeps its rights; redistribution is neither granted nor denied. Amtrak's feed has the same trains. (#244) |
| L | United States | `dart` | **unclear** ⁵ | DART's Trinity Railway Express and Silver Line (its light rail is type 0, buses dropped). DART's legal notice forbids commercial use of the website's materials without permission, not naming GTFS. Rolling calendar of about two weeks. (#244) |
| L | United States | `dcta` | open ("available for everyone to use, explore and share") | DCTA A-train, Denton – Carrollton, from DCTA's page for developers (Remix host). (#244) |
| L | United States | `frontrunner` | **unclear** ⁵ | UTA FrontRunner (TRAX and buses are dropped). UTA's developer terms page no longer resolves; its website terms allow personal, non-commercial use. (#244) |
| L | United States | `gold-runner` | **unclear** ⁵ | Gold Runner (ex-San Joaquins), Oakland/Sacramento – Bakersfield (Trillium-hosted). (#244) |
| L | United States | `marc` | **unclear** ⁵ | MARC, Maryland Transit Administration. Amtrak's feed has MARC trips too. (#244) |
| L | United States | `mbta` | MassDOT Developers License Agreement (not read) ⁵ | MBTA Commuter Rail with the CapeFLYER (subway, bus and ferry dropped). The agreement PDF linked from mbta.com/developers could not be read (HTTP 403). (#244) |
| L | United States | `metra` | **unclear** ⁵ | Metra, Chicago. Its header has spaces after the commas, which the CSV reader trims. Its licence page could not be read (HTTP 403). (#244) |
| L | United States | `metrolink` | **unclear** ⁵ | Metrolink, Southern California. (#244) |
| L | United States | `mta-lirr` | MTA data feed terms | Long Island Rail Road. MTA's terms, accepted by accessing the feeds: no serving the data from MTA's servers, no claim that it is accurate or that the app is licensed by MTA. (#244) |
| L | United States | `mta-metro-north` | MTA data feed terms | Metro-North Railroad. Same terms as LIRR. (#244) |
| L | United States | `mta-staten-island` | MTA data feed terms | Staten Island Railway, the only type 2 route in NYC Transit's subway feed (the subway is type 1). Same terms as LIRR. (#244) |
| L | United States | `rail-runner` | **unclear** ⁵ | New Mexico Rail Runner, Belen – Albuquerque – Santa Fe (Rio Metro's GTFS page links the file). Rio Metro's website disclaimer allows non-commercial use only and doesn't mention GTFS. (#244) |
| L | United States | `rtd-denver` | **unclear** ⁵ | RTD's commuter rail (A, B, G, N; light rail type 0 and buses dropped). The GTFS licence page the Mobility Database links is gone (HTTP 404). (#244) |
| L | United States | `sounder` | **unclear** ⁵ | Sound Transit's Sounder (Link light rail type 0 and buses dropped). Sound Transit's website terms don't mention GTFS. (#244) |
| L | United States | `south-shore` | **unclear** ⁵ | South Shore Line, Chicago – South Bend (NICTD). (#244) |
| L | United States | `sunrail` | none stated (data "as is") | SunRail, Orlando. FDOT's download page gives the data as is, with no licence. (#244) |
| L | United States | `vre` | **unclear** ⁵ | Virginia Railway Express. (#244) |
| – | Georgia | | **unclear** | Georgian Railway's official feed (georailway.com, updated 2026-12-07, ~0.9 MB), which Transitous uses since 2026-10-22; jbb has an older copy. Includes the Baku–Tbilisi and Yerevan–Tbilisi trains. No through passenger train to Turkey, so it would be an island linked only to Armenia and Azerbaijan. |
| – | Armenia | | ODbL (Transitous) | South Caucasus Railway (jbb, updated 2026-12-09). Reaches the rest of the network only through Georgia. |
| – | Azerbaijan | | | No feed of its own. Only the Baku–Tbilisi train, inside Georgia's feed. Timetables are only on ADY's ticket site. |
| No GTFS found | Albania, Belarus, Russia, Kazakhstan | | | Albania has no passenger trains at all: Durrës–Tirana–airport is being rebuilt, service planned for 2027. Belarus publishes its timetable only on its website and Yandex. Russia: only Moscow buses/trams and an expired St Petersburg metro feed. Transitous has no file for Belarus or Kazakhstan. |

Not needed: Liechtenstein and Monaco, covered by neighbours' feeds (checked 2026-12-09: Schaan-Vaduz is in the Swiss feed, Monaco-Monte-Carlo in SNCF's); Andorra, San Marino, Malta, Iceland, Cyprus and Vatican City have no regular passenger rail.

**Cross-border operators** (not in any national feed; the source name is the operator)

| Status | Operator | Feed | Licence | Notes |
|---|---|---|---|---|
| L | Eurostar | `eurostar` | Etalab 2.0 | Official, includes ex-Thalys (Paris/Brussels–London, Amsterdam, Cologne). |
| L | European Sleeper | `european-sleeper` | ODbL | Night trains Brussels/Amsterdam–Berlin–Prague, also Paris and Milan. Its stop "Aachen Hauptbahnhof" doesn't merge with "Aachen Hbf" (name similarity 0.33). |
| L | Trenitalia France | `trenitalia-france` | Etalab 2.0 | Paris–Lyon–Turin–Milan. |

**Licences** (checked 2026-10-13, S27). Taken from the publisher's own page where it could be read, otherwise from the Transitous source list (https://transitous.org/sources/) or the Mobility Database catalogue. CC BY, CC BY-SA, ODbL, NLOD, Etalab and OGL-ROU all allow public and commercial use with attribution, so the site needs a page naming every source.

- ¹ Not a standard open licence:
  - Great Britain: the timetable comes from National Rail (NRE developer terms: publishing, including commercial use, is allowed with the credit "Powered by National Rail Enquiries"). Aubin's compilation states no licence of its own.
  - Hungary: MÁV gives the feed free to registered developers for building apps, but names no licence (Transitous lists CC0).
  - Portugal (CP): its Portuguese NAP record 176 says "No licence – No contract" (free, no terms).
  - Spain (OUIGO): Spanish NAP licence (LDA). Commercial use is allowed, but it requires the credit "Powered by MITRAMS" with a link, and shares raw data alike. OUIGO's own licence is unknown.
  - Turkey: the generator is MIT, but the timetable is taken from TCDD's website, and TCDD has published no licence for it.
- ² Only from Transitous; no licence page found at the publisher.
- ³ CC BY-NC-SA 4.0, stated in each feed's `LICENSE.txt` at Petr Novák's gtfs-rehost (checked 2026-12-09): sharing and adapting with credit and a link to the licence, adapted versions under the same licence, **non-commercial use only**. The licence covers the feed as compiled; the timetables come from the operators' public timetables. Kosovo and Moldova are loaded under it; whether RailRadius counts as non-commercial is the owner's decision, and the same decision settles Bosnia.
- ⁴ Amtrak publishes its GTFS (content.amtrak.com) with no licence or terms of its own (checked 2026-12-15: no licence in the Mobility Database entry, nothing on amtrak.com that mentions GTFS). Its general Web Notices & Site Terms of Use forbid copying or redistributing the site's "Materials" ("any data, text, …") without written permission, but don't say whether they cover the feed. The owner chose to load it like the other unclear feeds (#244); written permission from Amtrak would settle it.
- ⁵ No licence for the data found on the publisher's pages (checked 2026-12-15): only general website terms, which don't mention GTFS, some of them allowing personal or non-commercial use only, or a licence page that can't be read. The owner chose to load these like Amtrak (#244). TriMet's WES is left out: its developer terms call schedules TriMet's property and forbid distribution without written consent. SEPTA, Hartford Line, ACE, SMART and NJ Transit need a form or click-through agreement first, which only the owner can complete.
- ⁶ exo's open-data page says "CC-BY" without a version; its general website terms of 2002 allow copies for personal, non-commercial use only, without saying whether they cover the data.
- ⁵ Transport for NSW's dataset page (opendata.transport.nsw.gov.au/dataset/timetables-complete-gtfs, checked 2026-12-15) states a Creative Commons Attribution licence but shows "Login to download" for each file. The owner chose the Mobility Database mirror, which serves the same file without a login (the publisher's own file URL also answered without one) (#244).
- ⁶ Metlink's developer portal (opendata.metlink.org.nz/getting-started) licenses its open data under CC BY 4.0, credited to GWRC. Its GTFS page (metlink.org.nz/legal/general-transit-feed-specification) says that clicking the download link means agreeing to its Terms of Use, which only disclaim liability and allow the feed to change or stop. The owner accepted that (#244).
- **unclear**: no licence found anywhere. These are the jbb feeds that Transitous lists without a licence (Bulgaria, Greece, Ukraine), Serbia's GitLab feed, Cotral, Slovakia (data.slovensko.sk only renders in a browser; an older Mobility Database entry said CC0) and Northern Ireland's zip on disk (a busmaps.com derivative whose licence page is gone; its replacement in `gtfs-feeds.txt` is CC BY 4.0).

## Survey: rail feeds not loaded yet (2026-10-05)

Superseded for the gaps below and extended to the whole world by [`gtfs-sources-world.md`](gtfs-sources-world.md) (2026-11-29, #202).

Found by scanning every European static feed in the Transitous catalogue, the Mobility Database catalogue and Transitland Atlas (~2,200 feeds) for routes the loader keeps as rail (route type 2, 100–106, 109). Each feed below was reachable, is a zip with rail routes and runs on 2026-10-05, unless noted; it is named by its publisher or host, not by URL. "MDB mirror" means the Mobility Database's own copy. It also works where the original needs a login (Spanish NAP), and can serve as a fallback for any feed it lists.

**Countries we don't have**

| Country | Feed | Runs until | Notes |
|---|---|---|---|
| Georgia | jbb | 2027-06-11 | Not connected to the European network. |
| Armenia | jbb | 2027-06-13 | Not connected to the European network. |

**Cross-border operators missing from the national feeds**

| Operator | Feed | Runs until | Notes |
|---|---|---|---|
| Optima Express | community feed on GitHub | 2026-11-13 | Car train Villach–Edirne. |
| PKP Intercity to Germany | community feed on GitHub Pages | 2026-11-02 | 4 routes, rolling 30-day feed. |
| FlixTrain | FlixBus's own feed | | Inside the 29 MB FlixBus feed (3 rail routes). |
| Renfe France | data.gouv.fr | – | Empty calendar, unusable. |

**Operators missing in countries we have**

| Country | Operator | Feed | Runs until | Notes |
|---|---|---|---|---|
| Italy | ARST (Sardinian narrow gauge) | ARST's own feed | 2026-12-31 | 4 rail routes in a bus feed. |
| Italy | Trentino Trasporti (Trento–Malè) | Trentino Trasporti open data | 2027-06-25 | 1 rail route in a bus feed. |
| Italy | Ferrovia Circumetnea | MDB mirror | 2025-02-28 | Expired. |
| Spain | SFM (Mallorca) | TIB (Mallorca transport) | 2036-12-31 | 3 rail routes in a bus feed. |
| Spain | FEVE | MDB mirror | 2026-05-13 | Expired; no current source found. |
| Spain | Iryo | – | – | No GTFS published. |
| Poland | Narrow-gauge heritage lines | Polish community mirror | 2026-12-31 | 21 lines. |

Feeds that only duplicate what we load (German Verkehrsverbund feeds, regional Trenitalia feeds, Swedish/Norwegian per-operator feeds, the Polish operator feeds) are left out.

## Also worth knowing

- transitpdf's file hosts stopped resolving on 2026-10-05 and 2026-10-06; transitpdf.com no longer offers the files. jbb (host of several of our feeds) has rail feeds for Bulgaria, Greece, Romania, Serbia, Montenegro and Slovenia, which are the fallbacks in `gtfs-feeds.txt`.
- **German long-distance with train categories (checked 2026-10-05):** gtfs.de's free long-distance feed (424 KB, CC BY 4.0, data from DELFI e.V., updated weekly). Routes carry category + line (`ICE 33`, `IC 33`, `EC 85`, `ECE`, `EN`, `RJ`), but `trips.txt` has only `route_id, service_id, trip_id`: no train numbers or headsigns. Valid for only 30 days (2026-10-03 to 2026-11-02 in the checked download). Regional and full feeds exist in the same form. Paid plans (from €39/month) add headsigns, transfers.txt and full timetable validity; their page doesn't say whether train numbers are included. So no free German feed has both category and train number.
- Transitous post-processes DELFI with `scripts/de-DELFI.lua` (https://github.com/public-transport/transitous/blob/main/scripts/de-DELFI.lua): route type 101 → `ICE <number>`, 102 → `IC <number>` (`ECE` for a fixed list of route short names), leading zeros stripped.
- The Transitous feed catalogue (https://github.com/public-transport/transitous/tree/main/feeds, one JSON per country) is the best place to look for new or changed URLs.
