package io.smallrye.ffm.maven;

import static java.lang.constant.ConstantDescs.CD_Object;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.constant.ClassDesc;
import java.lang.reflect.AccessFlag;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Indexes classes and resources across the module's output directory and compile/test classpath,
 * and serves as a {@link ClassHierarchyResolver} for JDK {@link ClassFile} and {@code SimpleIR}.
 */
final class ClassPathIndex implements ClassHierarchyResolver, AutoCloseable {
    private static final ClassFile PARSER = ClassFile.of();
    private static final ClassHierarchyResolver DEFAULT_RESOLVER = ClassHierarchyResolver.defaultResolver();

    private final List<Entry> entries;
    private final ConcurrentMap<String, Optional<ClassModel>> classCache = new ConcurrentHashMap<>();
    private final ConcurrentMap<ClassDesc, ClassHierarchyInfo> hierarchyCache = new ConcurrentHashMap<>();

    private ClassPathIndex(List<Entry> entries) {
        this.entries = entries;
    }

    /**
     * {@return an empty classpath index}
     */
    static ClassPathIndex empty() {
        return new ClassPathIndex(List.of());
    }

    /**
     * Build a classpath index over {@code classesDirectory} and {@code classpathElements}.
     *
     * @param classesDirectory the project output classes directory (may be {@code null})
     * @param classpathElements additional classpath entries (directories or JARs, may be {@code null})
     * @return the newly opened index (caller must close)
     * @throws IOException if opening a classpath JAR fails
     */
    static ClassPathIndex open(Path classesDirectory, List<String> classpathElements) throws IOException {
        Set<Path> seen = new LinkedHashSet<>();
        List<Entry> entries = new ArrayList<>();
        if (classesDirectory != null) {
            addEntry(classesDirectory, seen, entries);
        }
        if (classpathElements != null) {
            for (String elem : classpathElements) {
                if (elem != null && !elem.isEmpty()) {
                    addEntry(Path.of(elem), seen, entries);
                }
            }
        }
        return new ClassPathIndex(List.copyOf(entries));
    }

    private static void addEntry(Path raw, Set<Path> seen, List<Entry> entries) throws IOException {
        if (!Files.exists(raw)) {
            return;
        }
        Path real = raw.toRealPath();
        if (!seen.add(real)) {
            return;
        }
        if (Files.isDirectory(real)) {
            entries.add(new DirEntry(real));
        } else if (Files.isRegularFile(real) && (real.getFileName().toString().endsWith(".jar")
                || real.getFileName().toString().endsWith(".zip"))) {
            entries.add(new JarEntry(real, new ZipFile(real.toFile())));
        }
    }

    /**
     * Look up and parse a class model by {@link ClassDesc}.
     *
     * @param desc the class descriptor (must not be {@code null} and must be a class or interface)
     * @return the parsed class model if found on the project classpath, or empty if absent (or JDK class)
     */
    Optional<ClassModel> findClass(ClassDesc desc) {
        if (desc == null || !desc.isClassOrInterface()) {
            return Optional.empty();
        }
        String internalName = toInternalName(desc);
        return findClassByInternalName(internalName);
    }

    /**
     * Look up and parse a class model by JVM internal name (e.g. {@code com/example/StructTm}).
     *
     * @param internalName the internal class name (must not be {@code null})
     * @return the parsed class model if found on the project classpath
     */
    Optional<ClassModel> findClassByInternalName(String internalName) {
        return classCache.computeIfAbsent(internalName, name -> {
            String resource = name + ".class";
            for (Entry entry : entries) {
                byte[] bytes = entry.readResource(resource);
                if (bytes != null) {
                    return Optional.of(PARSER.parse(bytes));
                }
            }
            return Optional.empty();
        });
    }

    /**
     * Find all resources matching the given relative resource path across the indexed entries.
     *
     * @param resourcePath the forward-slash-separated resource path (e.g. {@code META-INF/smallrye-ffm/layouts.yaml})
     * @return all matching resources in classpath order
     */
    List<NamedResource> findResources(String resourcePath) {
        List<NamedResource> found = new ArrayList<>();
        for (Entry entry : entries) {
            byte[] bytes = entry.readResource(resourcePath);
            if (bytes != null) {
                found.add(new NamedResource(entry.describe(resourcePath), bytes));
            }
        }
        return found;
    }

    /**
     * Determine whether {@code candidate} is a class or interface that directly or transitively implements
     * {@code targetInterface}.
     *
     * @param candidate the candidate class descriptor
     * @param targetInterface the interface descriptor
     * @return {@code true} if {@code candidate} is assignable to {@code targetInterface}
     */
    boolean implementsInterface(ClassDesc candidate, ClassDesc targetInterface) {
        if (candidate == null || !candidate.isClassOrInterface()) {
            return false;
        }
        if (candidate.equals(targetInterface)) {
            return true;
        }
        Optional<ClassModel> cmOpt = findClass(candidate);
        if (cmOpt.isPresent()) {
            ClassModel cm = cmOpt.get();
            for (ClassEntry iface : cm.interfaces()) {
                if (implementsInterface(iface.asSymbol(), targetInterface)) {
                    return true;
                }
            }
            if (cm.superclass().isPresent()) {
                return implementsInterface(cm.superclass().get().asSymbol(), targetInterface);
            }
            return false;
        }
        try {
            Class<?> c = Class.forName(binaryName(candidate), false, ClassPathIndex.class.getClassLoader());
            Class<?> t = Class.forName(binaryName(targetInterface), false, ClassPathIndex.class.getClassLoader());
            return t.isAssignableFrom(c);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    @Override
    public ClassHierarchyInfo getClassInfo(ClassDesc classDesc) {
        return hierarchyCache.computeIfAbsent(classDesc, cd -> {
            if (!cd.isClassOrInterface()) {
                return DEFAULT_RESOLVER.getClassInfo(cd);
            }
            Optional<ClassModel> cmOpt = findClass(cd);
            if (cmOpt.isPresent()) {
                ClassModel cm = cmOpt.get();
                if (cm.flags().has(AccessFlag.INTERFACE)) {
                    return ClassHierarchyInfo.ofInterface();
                }
                ClassDesc superDesc = cm.superclass().map(ClassEntry::asSymbol).orElse(CD_Object);
                return ClassHierarchyInfo.ofClass(superDesc);
            }
            return DEFAULT_RESOLVER.getClassInfo(cd);
        });
    }

    @Override
    public void close() throws IOException {
        IOException first = null;
        for (Entry entry : entries) {
            try {
                entry.close();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                } else {
                    first.addSuppressed(e);
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }

    static String toInternalName(ClassDesc desc) {
        String d = desc.descriptorString();
        if (!d.startsWith("L") || !d.endsWith(";")) {
            throw new IllegalArgumentException("Not a class or interface descriptor: " + d);
        }
        return d.substring(1, d.length() - 1);
    }

    static String binaryName(ClassDesc desc) {
        return toInternalName(desc).replace('/', '.');
    }

    /**
     * A named resource discovered on the classpath.
     *
     * @param sourceDescription human-readable origin description
     * @param bytes resource bytes
     */
    record NamedResource(String sourceDescription, byte[] bytes) {
    }

    private sealed interface Entry extends AutoCloseable {
        byte[] readResource(String resourcePath);

        String describe(String resourcePath);

        @Override
        void close() throws IOException;
    }

    private record DirEntry(Path root) implements Entry {
        @Override
        public byte[] readResource(String resourcePath) {
            Path p = root.resolve(resourcePath);
            if (Files.isRegularFile(p)) {
                try {
                    return Files.readAllBytes(p);
                } catch (IOException e) {
                    throw new IllegalStateException("Failed to read " + p, e);
                }
            }
            return null;
        }

        @Override
        public String describe(String resourcePath) {
            return root.resolve(resourcePath).toString();
        }

        @Override
        public void close() {
        }
    }

    private record JarEntry(Path jarPath, ZipFile zipFile) implements Entry {
        @Override
        public byte[] readResource(String resourcePath) {
            ZipEntry ze = zipFile.getEntry(resourcePath);
            if (ze == null || ze.isDirectory()) {
                return null;
            }
            try (InputStream is = zipFile.getInputStream(ze)) {
                return is.readAllBytes();
            } catch (IOException e) {
                throw new IllegalStateException("Failed to read " + resourcePath + " from " + jarPath, e);
            }
        }

        @Override
        public String describe(String resourcePath) {
            return jarPath + "!/" + resourcePath;
        }

        @Override
        public void close() throws IOException {
            zipFile.close();
        }
    }
}
