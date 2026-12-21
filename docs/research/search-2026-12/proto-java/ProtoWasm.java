import org.teavm.jso.JSExport;
import org.teavm.jso.typedarrays.Int8Array;

// The Java prototype's exports for TeaVM's WebAssembly GC build (proto-teavm/pom.xml), driven by bench-wasm.mjs.
public final class ProtoWasm {
    private static ProtoSearch proto;

    private ProtoWasm() {
    }

    public static void main(String[] args) {
    }

    @JSExport
    public static void load(Int8Array flat) {
        proto = new ProtoSearch(flat.copyToJavaArray());
        proto.initScratch();
    }

    /** Searches from the station index and returns how many stations it reached. */
    @JSExport
    public static int search(int start, int maxTransfers) {
        proto.search(start, maxTransfers);
        return proto.resTouchedN;
    }
}
