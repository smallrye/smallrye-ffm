package io.smallrye.ffm.maven;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import io.smallrye.common.cpu.CPU;
import io.smallrye.common.os.OS;

/**
 * Parses and validates external structure/union layout definitions from YAML resources
 * ({@code META-INF/smallrye-ffm/layouts.yaml} or an explicitly configured file).
 */
final class ExternalLayouts {
    /**
     * Standard classpath resource path for external layout definitions.
     */
    static final String DEFAULT_RESOURCE_PATH = "META-INF/smallrye-ffm/layouts.yaml";

    private static final Set<String> VALID_AS_TYPES = Set.of(
            "stdc_char", "stdc_signed_char", "stdc_unsigned_char",
            "stdc_short", "stdc_unsigned_short",
            "stdc_int", "stdc_unsigned_int",
            "stdc_long", "stdc_unsigned_long",
            "stdc_long_long", "stdc_unsigned_long_long",
            "stdc_bool", "stdc_wchar_t",
            "s8", "s16", "s32", "s64",
            "u8", "u16", "u32", "u64",
            "f32", "f64",
            "intptr", "uintptr", "ssize_t", "size_t", "off_t",
            "ptr");

    private final Map<String, TypeSpec> structs;

    private ExternalLayouts(Map<String, TypeSpec> structs) {
        this.structs = structs;
    }

    /**
     * {@return an empty external layout configuration}
     */
    static ExternalLayouts empty() {
        return new ExternalLayouts(Map.of());
    }

    /**
     * Load and validate external layout configurations from {@code explicitFile} (if non-null)
     * and any {@code META-INF/smallrye-ffm/layouts.yaml} resources found on {@code index}.
     *
     * @param explicitFile optional explicit YAML file (may be {@code null})
     * @param index classpath index (must not be {@code null})
     * @return the merged external layout configuration
     * @throws IOException if reading the explicit file fails
     */
    static ExternalLayouts load(Path explicitFile, ClassPathIndex index) throws IOException {
        Map<String, TypeSpec> merged = new LinkedHashMap<>();
        Map<String, String> origins = new LinkedHashMap<>();
        if (explicitFile != null) {
            if (!Files.isRegularFile(explicitFile)) {
                throw new IllegalArgumentException("Configured layoutsFile does not exist: " + explicitFile);
            }
            parseInto(explicitFile.toString(), Files.readAllBytes(explicitFile), merged, origins);
        }
        for (ClassPathIndex.NamedResource res : index.findResources(DEFAULT_RESOURCE_PATH)) {
            if (explicitFile != null && res.sourceDescription().equals(explicitFile.toString())) {
                continue;
            }
            parseInto(res.sourceDescription(), res.bytes(), merged, origins);
        }
        return new ExternalLayouts(Map.copyOf(merged));
    }

    /**
     * Parse YAML bytes directly (intended for tests and internal loading).
     *
     * @param sourceDescription human-readable origin description
     * @param yamlBytes raw UTF-8 YAML content
     * @return the parsed external layouts
     */
    static ExternalLayouts parse(String sourceDescription, byte[] yamlBytes) {
        Map<String, TypeSpec> merged = new LinkedHashMap<>();
        parseInto(sourceDescription, yamlBytes, merged, new LinkedHashMap<>());
        return new ExternalLayouts(Map.copyOf(merged));
    }

    /**
     * Look up external layout rules for a binary class name (e.g. {@code com.example.StructTm}).
     *
     * @param binaryClassName the binary class name
     * @return the type specification, or {@code null} if not declared
     */
    TypeSpec get(String binaryClassName) {
        return structs.get(binaryClassName);
    }

    /**
     * {@return all declared struct/union entries keyed by binary class name}
     */
    Map<String, TypeSpec> structs() {
        return structs;
    }

    private static void parseInto(String origin, byte[] bytes, Map<String, TypeSpec> merged,
            Map<String, String> origins) {
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        Object rawRoot;
        try (InputStreamReader reader = new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            rawRoot = yaml.load(reader);
        } catch (YAMLException | IOException e) {
            throw new IllegalArgumentException("Failed to parse YAML layouts from " + origin + ": " + e.getMessage(), e);
        }
        if (rawRoot == null) {
            return;
        }
        Map<String, Object> root = requireStringMap(rawRoot, origin + " root");
        for (String key : root.keySet()) {
            if (!"structs".equals(key)) {
                throw new IllegalArgumentException(
                        "Unknown top-level key '" + key + "' in " + origin + " (expected 'structs')");
            }
        }
        Object rawStructs = root.get("structs");
        if (rawStructs == null) {
            return;
        }
        Map<String, Object> structsMap = requireStringMap(rawStructs, origin + " 'structs'");
        for (Map.Entry<String, Object> entry : structsMap.entrySet()) {
            String className = entry.getKey();
            String prevOrigin = origins.putIfAbsent(className, origin);
            if (prevOrigin != null) {
                throw new IllegalArgumentException("Duplicate external layout definition for " + className
                        + " in " + origin + " (already defined in " + prevOrigin + ")");
            }
            TypeSpec spec = parseTypeSpec(className, entry.getValue(), origin);
            merged.put(className, spec);
        }
    }

    private static TypeSpec parseTypeSpec(String className, Object rawSpec, String origin) {
        String ctx = origin + " struct '" + className + "'";
        Map<String, Object> map = requireStringMap(rawSpec, ctx);
        for (String key : map.keySet()) {
            if (!"rules".equals(key)) {
                throw new IllegalArgumentException("Unknown key '" + key + "' in " + ctx + " (expected 'rules')");
            }
        }
        Object rawRules = map.get("rules");
        if (!(rawRules instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException(ctx + " must define a non-empty 'rules' list");
        }
        List<PlatformRule> rules = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            rules.add(parseRule(list.get(i), ctx + " rule[" + i + "]"));
        }
        return new TypeSpec(className, List.copyOf(rules));
    }

    private static PlatformRule parseRule(Object rawRule, String ctx) {
        Map<String, Object> map = requireStringMap(rawRule, ctx);
        for (String key : map.keySet()) {
            switch (key) {
                case "os", "cpu", "unsupported", "size", "align", "members" -> {
                }
                default -> throw new IllegalArgumentException("Unknown key '" + key + "' in " + ctx);
            }
        }
        String osExpr = map.containsKey("os") ? requireNonEmptyString(map.get("os"), ctx + ".os") : "*";
        String cpuExpr = map.containsKey("cpu") ? requireNonEmptyString(map.get("cpu"), ctx + ".cpu") : "*";
        validateOsExpr(osExpr, ctx + ".os");
        validateCpuExpr(cpuExpr, ctx + ".cpu");

        boolean unsupported = false;
        if (map.containsKey("unsupported")) {
            Object rawUnsupported = map.get("unsupported");
            if (!(rawUnsupported instanceof Boolean b)) {
                throw new IllegalArgumentException(ctx + ".unsupported must be a boolean");
            }
            unsupported = b;
        }
        if (unsupported) {
            if (map.containsKey("size") || map.containsKey("align") || map.containsKey("members")) {
                throw new IllegalArgumentException(ctx + " with unsupported=true must not specify size, align, or members");
            }
            return new PlatformRule(osExpr, cpuExpr, true, null, null, Map.of());
        }

        Long size = map.containsKey("size") ? requireNonNegativeLong(map.get("size"), ctx + ".size") : null;
        Long align = map.containsKey("align") ? requirePowerOfTwo(map.get("align"), ctx + ".align") : null;
        Map<String, MemberSpec> members = new LinkedHashMap<>();
        if (map.containsKey("members")) {
            Map<String, Object> rawMembers = requireStringMap(map.get("members"), ctx + ".members");
            for (Map.Entry<String, Object> me : rawMembers.entrySet()) {
                members.put(me.getKey(), parseMember(me.getValue(), ctx + ".members." + me.getKey()));
            }
        }
        if (members.isEmpty() && size == null) {
            throw new IllegalArgumentException(ctx + " must specify at least 'members' or 'size'");
        }
        return new PlatformRule(osExpr, cpuExpr, false, size, align, Map.copyOf(members));
    }

    private static MemberSpec parseMember(Object rawMember, String ctx) {
        Map<String, Object> map = requireStringMap(rawMember, ctx);
        for (String key : map.keySet()) {
            switch (key) {
                case "offset", "as", "align" -> {
                }
                default -> throw new IllegalArgumentException("Unknown key '" + key + "' in " + ctx);
            }
        }
        Long offset = map.containsKey("offset") ? requireNonNegativeLong(map.get("offset"), ctx + ".offset") : null;
        String asName = null;
        if (map.containsKey("as")) {
            asName = requireNonEmptyString(map.get("as"), ctx + ".as");
            if (!VALID_AS_TYPES.contains(asName)) {
                throw new IllegalArgumentException("Invalid AsType '" + asName + "' in " + ctx + ".as");
            }
        }
        Long align = map.containsKey("align") ? requirePowerOfTwo(map.get("align"), ctx + ".align") : null;
        return new MemberSpec(offset, asName, align);
    }

    private static void validateOsExpr(String expr, String ctx) {
        for (String rawToken : expr.split(",")) {
            String token = rawToken.trim();
            if (token.isEmpty()) {
                throw new IllegalArgumentException("Empty token in " + ctx + ": '" + expr + "'");
            }
            if ("*".equals(token)) {
                continue;
            }
            String name = token.startsWith("!") ? token.substring(1).trim() : token;
            if (name.isEmpty() || !isKnownOs(name)) {
                throw new IllegalArgumentException("Unknown OS '" + name + "' in " + ctx);
            }
        }
    }

    private static void validateCpuExpr(String expr, String ctx) {
        for (String rawToken : expr.split(",")) {
            String token = rawToken.trim();
            if (token.isEmpty()) {
                throw new IllegalArgumentException("Empty token in " + ctx + ": '" + expr + "'");
            }
            if ("*".equals(token)) {
                continue;
            }
            String name = token.startsWith("!") ? token.substring(1).trim() : token;
            if (name.isEmpty() || !isKnownCpu(name)) {
                throw new IllegalArgumentException("Unknown CPU '" + name + "' in " + ctx);
            }
        }
    }

    private static boolean isKnownOs(String name) {
        for (OS os : OS.values()) {
            if (os.name().equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isKnownCpu(String name) {
        for (CPU cpu : CPU.values()) {
            if (cpu.name().equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> requireStringMap(Object obj, String ctx) {
        if (!(obj instanceof Map<?, ?> raw)) {
            throw new IllegalArgumentException("Expected mapping at " + ctx);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("Expected string key at " + ctx + ", got " + entry.getKey());
            }
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static String requireNonEmptyString(Object obj, String ctx) {
        if (!(obj instanceof String s) || s.trim().isEmpty()) {
            throw new IllegalArgumentException("Expected non-empty string at " + ctx);
        }
        return s.trim();
    }

    private static long requireNonNegativeLong(Object obj, String ctx) {
        if (obj instanceof Integer i) {
            if (i < 0) {
                throw new IllegalArgumentException(ctx + " must be non-negative, got " + i);
            }
            return i.longValue();
        }
        if (obj instanceof Long l) {
            if (l < 0L) {
                throw new IllegalArgumentException(ctx + " must be non-negative, got " + l);
            }
            return l;
        }
        throw new IllegalArgumentException(ctx + " must be an integer");
    }

    private static long requirePowerOfTwo(Object obj, String ctx) {
        long val = requireNonNegativeLong(obj, ctx);
        if (val <= 0L || (val & (val - 1L)) != 0L) {
            throw new IllegalArgumentException(ctx + " must be a positive power of 2, got " + val);
        }
        return val;
    }

    /**
     * External rules for one {@code @Struct} or {@code @Union} class.
     *
     * @param className binary class name
     * @param rules ordered platform rules (first-match)
     */
    record TypeSpec(String className, List<PlatformRule> rules) {
    }

    /**
     * One platform-matching rule for a {@code @Struct} or {@code @Union}.
     *
     * @param osExpr OS filter expression
     * @param cpuExpr CPU filter expression
     * @param unsupported {@code true} if the type is explicitly unsupported on matching platforms
     * @param size optional explicit total byte size
     * @param align optional explicit minimum byte alignment
     * @param members member specs keyed by Java field name
     */
    record PlatformRule(String osExpr, String cpuExpr, boolean unsupported, Long size, Long align,
            Map<String, MemberSpec> members) {
        boolean matches(PlatformSpecs.Target target) {
            return PlatformSpecs.matchesSpec(osExpr, target.os().name())
                    && PlatformSpecs.matchesSpec(cpuExpr, target.cpu().name());
        }

        String toConditionString() {
            boolean allOs = "*".equals(osExpr);
            boolean allCpu = "*".equals(cpuExpr);
            if (allOs && allCpu) {
                return "*";
            }
            if (allOs) {
                return "cpu=" + cpuExpr;
            }
            if (allCpu) {
                return "os=" + osExpr;
            }
            return "os=" + osExpr + ";cpu=" + cpuExpr;
        }
    }

    /**
     * External specification for a single field within a platform rule.
     *
     * @param offset byte offset within the struct/union, or {@code null} if omitted
     * @param asTypeName optional {@code AsType} override name
     * @param align optional byte alignment override
     */
    record MemberSpec(Long offset, String asTypeName, Long align) {
    }
}
