// The settings of each feed whose not-rail stop and edge rules generate.mjs makes (#244). A feed needs them when it
// files metros, trams or monorails as rail and runs their trains through onto railways as one trip, so that
// not-rail.txt's agency rules would drop railway sections too. Every exception names why it was checked by hand.
//   label: how the rules' headings name the feed
//   country: ISO 3166-1 alpha-2 code of the OSM area the routes, stations and tracks come from
//   normalizeName: a stop or OSM name as both are compared, the feed's and OSM's spelling made alike
//   throughService: an OSM train route whose name matches runs metro trains through onto a railway and is mapped over
//     the metro too, so it counts as a metro route
//   metroName / railName: a stop whose feed name matches is a metro's or a railway's, whatever OSM says
//   railStops: stop IDs that are rail stations, whatever OSM says
//   railHops / metroHops: pairs of stop IDs whose hop is rail / a metro's, whatever OSM says

// The feed tells a metro's station from a railway's of the same name with the operator in brackets
const JAPANESE_BRACKETS = /[（(][^）)]*[）)]/g;

export const FEEDS = {
  japan: {
    label: 'Japan',
    country: 'JP',
    normalizeName: name => name.replace(JAPANESE_BRACKETS, '').replace(/\s+/g, '').replace(/駅$/, '')
      .replace(/ヶ/g, 'ケ').replace(/ヵ/g, 'カ'),
    throughService: /直通/,
    metroName: /[（(](東京メトロ|都営|大阪メトロ|横浜市営|名古屋市営|神戸市営|京都市営|福岡市営|札幌市営|仙台市営|モノレール|嵐電|とさでん|広電|鹿児島市電)[）)]/,
    railName: /[（(](ＪＲ|JR|京急)[）)]/,
    railStops: {
      9978: "Kadoma-shi: Keihan's station too, which OSM's Keihan routes name otherwise",
      5525: 'Dokkyo-daigakumae (Tobu): no OSM route or track found next to it',
      7880: 'Aso-Shimodajo (Minami Aso Railway): no OSM route or track found next to it',
      // The feed has one stop for a railway and a metro or tram; OSM has the railway's station under another name or
      // beside it
      2871: 'Wadamisaki: the terminus of JR West\'s Wadamisaki Line too',
      5828: 'Oshiage: Keisei and Tobu run on to it',
      7988: 'Gomemmachi: on the way of Tosa Kuroshio\'s Gomen-Nahari Line, not only the tram\'s',
      9781: 'Yodoyabashi: the terminus of the Keihan Main Line too',
      9806: 'Temmabashi: on the Keihan Main Line too',
      9967: 'Kitahama: on the Keihan Main Line too',
      10118: 'Tenjimbashisuji-6-chome: the terminus of the Hankyu Senri Line too',
    },
    railHops: [
      ['1874', '5518', 'Kita-Senju–Kosuge: Tobu Skytree Line, which OSM routes leave unlinked'],
      ['10314', '10927', 'Kosoku-Nagata–Itayado: Kobe Rapid Transit, which OSM routes leave unlinked'],
      ['5802', '5828', "Aoto–Oshiage: the hop of Keisei's airport trains over their own line's stops"],
    ],
    metroHops: [
      ['2804', '10068', 'Sumiyoshi–Uozaki: Rokko Liner'],
      ['2816', '10209', 'Shin-Kobe–Tanigami: Hokushin Line'],
      ['2029', '6050', "Kannai–Kamiooka: the Blue Line rapid's hop over its own stops"],
      ['1780', '6019', "Shin-Yokohama–Yokohama: the Blue Line rapid's hop over its own stops"],
      ['1621', '5828', "Kinshicho–Oshiage: the metro's Hanzomon Line, whose trains run on over Tobu's line"],
    ],
  },
};
