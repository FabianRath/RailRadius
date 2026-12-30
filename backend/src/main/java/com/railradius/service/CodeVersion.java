package com.railradius.service;

import com.railradius.util.ContentVersion;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Names the code that a build tool runs, so a file it built is built again after a change to that code only: a hash of
 * the tool's class, of every class of ours it can reach and of the resource files those name, the names of the library
 * jars they use, and the Java version. Classes and resources are found through the constant pools, also in descriptors
 * and signatures, so none has to be listed by hand and a new helper is never forgotten. It also names the code that
 * parses a feed ({@link FeedKey}).
 */
final class CodeVersion {

    private static final String OWN_PACKAGE = "com/railradius/";
    private static final String CLASS_SUFFIX = ".class";
    // A class name, bare or within a descriptor or signature
    private static final Pattern CLASS_NAME = Pattern.compile("(?:^|[L\\[(;<])((?:[a-z_][\\w]*/)+[A-Z_$][\\w$]*)");
    private static final String JDK_PACKAGE = "java/";
    // The name of a resource file, as the classes that read one hold it: "/station-aliases.txt"
    private static final Pattern RESOURCE_NAME = Pattern.compile("/?([\\w-]+/)*[\\w-]+\\.[a-z]+");
    private static final Pattern JAR_NAME = Pattern.compile("([^/!]+\\.jar)!/(?!.*\\.jar!/)");

    private CodeVersion() {
    }

    static String of(Class<?> tool) throws IOException {
        return of(List.of(tool), Set.of());
    }

    /** Of several tools together, without the resources named in leftOut, whose caller names their content itself. */
    static String of(List<Class<?>> tools, Set<String> leftOut) throws IOException {
        Set<String> files = new TreeSet<>();
        Set<String> jars = new TreeSet<>();
        for (Class<?> tool : tools) collect(tool, files, jars);
        files.removeAll(leftOut);
        Class<?> tool = tools.getFirst();
        MessageDigest digest = ContentVersion.digest();
        for (String name : files) {
            digest.update(name.getBytes(StandardCharsets.UTF_8));
            digest.update(bytes(tool, name));
        }
        return HexFormat.of().formatHex(digest.digest()) + " on Java " + Runtime.version() + " with " + jars;
    }

    /** The class files of ours that the tool can reach, itself included, their resources, and the libraries' jars. */
    static void collect(Class<?> tool, Set<String> files, Set<String> jars) throws IOException {
        Deque<String> open = new ArrayDeque<>();
        String toolFile = tool.getName().replace('.', '/') + CLASS_SUFFIX;
        files.add(toolFile);
        open.add(toolFile);
        // A class is named in many constant pools; asking the class loader for it once is enough
        Set<String> looked = new HashSet<>();
        while (!open.isEmpty()) {
            for (PoolEntry entry : ClassFile.of().parse(bytes(tool, open.remove())).constantPool()) {
                if (!(entry instanceof Utf8Entry utf8)) continue;
                String text = utf8.stringValue();
                Matcher names = CLASS_NAME.matcher(text);
                while (names.find()) {
                    String file = names.group(1) + CLASS_SUFFIX;
                    if (file.startsWith(JDK_PACKAGE) || !looked.add(file)) continue;
                    URL found = tool.getClassLoader().getResource(file);
                    if (found == null) continue;
                    if (file.startsWith(OWN_PACKAGE)) {
                        if (files.add(file)) open.add(file);
                    } else {
                        Matcher jar = JAR_NAME.matcher(found.toString());
                        if (jar.find()) jars.add(jar.group(1));
                    }
                }
                if (RESOURCE_NAME.matcher(text).matches()) {
                    String file = text.startsWith("/") ? text.substring(1) : text;
                    if (tool.getClassLoader().getResource(file) != null) files.add(file);
                }
            }
        }
    }

    private static byte[] bytes(Class<?> tool, String file) throws IOException {
        try (InputStream in = tool.getClassLoader().getResourceAsStream(file)) {
            return in.readAllBytes();
        }
    }
}
