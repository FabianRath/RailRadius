package com.railradius.service;

import java.util.List;

/** The names and field numbers of the .osm.pbf format (fileformat.proto, osmformat.proto), by message. */
final class OsmPbfFormat {

    static final String HEADER_BLOB = "OSMHeader", DATA_BLOB = "OSMData";
    /** The features a reader has to know, and the one a header lists for a sorted file. */
    static final List<String> REQUIRED_FEATURES = List.of("OsmSchema-V0.6", "DenseNodes");
    static final String SORTED = "Sort.Type_then_ID";

    private OsmPbfFormat() {
    }

    static final class BlobHeader {
        static final int TYPE = 1, DATA_SIZE = 3;
    }

    static final class Blob {
        static final int RAW = 1, RAW_SIZE = 2, ZLIB = 3;
    }

    static final class HeaderBlock {
        static final int BOX = 1, REQUIRED = 4, OPTIONAL = 5, PROGRAM = 16, TIMESTAMP = 32, SEQUENCE = 33, URL = 34;
    }

    static final class Block {
        static final int STRINGS = 1, GROUP = 2, GRANULARITY = 17, DATE_GRANULARITY = 18;
        static final int LAT_OFFSET = 19, LON_OFFSET = 20;
        /** The one field of the string table. */
        static final int STRING = 1;
    }

    static final class Group {
        static final int NODE = 1, DENSE = 2, WAY = 3, RELATION = 4;
    }

    static final class Dense {
        static final int ID = 1, INFO = 5, LAT = 8, LON = 9, KEYS_VALS = 10;
    }

    static final class InfoField {
        static final int VERSION = 1, TIMESTAMP = 2, CHANGESET = 3, USER_ID = 4, USER = 5, VISIBLE = 6;
    }

    /** A way or relation. */
    static final class Element {
        static final int ID = 1, KEYS = 2, VALUES = 3, INFO = 4;
        static final int WAY_NODES = 8, ROLES = 8, MEMBER_IDS = 9, MEMBER_TYPES = 10;
    }
}
