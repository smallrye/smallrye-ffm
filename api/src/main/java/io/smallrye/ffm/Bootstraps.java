package io.smallrye.ffm;

import static java.lang.invoke.MethodHandles.*;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.GroupLayout;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.PaddingLayout;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.SequenceLayout;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.UnionLayout;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.invoke.WrongMethodTypeException;
import java.lang.reflect.UndeclaredThrowableException;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import io.smallrye.common.constraint.Assert;
import io.smallrye.common.cpu.CPU;
import io.smallrye.common.os.OS;

/**
 * Bootstraps and utilities for automatically linking {@code native} methods.
 */
public final class Bootstraps {
    private Bootstraps() {
    }

    private static final Linker.Option[] NO_OPTIONS = new Linker.Option[0];
    private static final MemoryLayout[] NO_LAYOUTS = new MemoryLayout[0];

    /* @formatter:off */
    /**
     * Per-class library search paths, keyed by the class that registered them.
     * Uses {@link ClassValue} to avoid preventing class unloading (unlike a plain
     * {@code ConcurrentHashMap<Class<?>, ...>} which would hold strong references
     * to the class and its class loader).
     * A {@code null} reference value indicates no search paths have been registered.
     */
    private static final ClassValue<AtomicReference<List<String>>> librarySearchPaths = new ClassValue<>() {
        @Override
        protected AtomicReference<List<String>> computeValue(final Class<?> type) {
            return new AtomicReference<>();
        }
    };
    /* @formatter:on */

    /**
     * A constant bootstrap for dynamic constants which resolves to a {@link VarHandle}
     * corresponding to the named call state variable.
     * The {@code VarHandle} will accept the call state buffer {@link MemorySegment}
     * and a {@code long} offset (typically just set to {@code 0L}).
     *
     * @param lookup the caller lookup (populated by the JDK) (must not be {@code null})
     * @param name the call state buffer group member name (e.g. {@code "errno"}) (must not be {@code null})
     * @param type the type {@code VarHandle.class} (must not be {@code null})
     * @return the {@code VarHandle} for the call state handle (not {@code null})
     */
    public static VarHandle callStateHandle(MethodHandles.Lookup lookup, String name, Class<VarHandle> type) {
        if (type != VarHandle.class) {
            throw wrongType();
        }
        return Linker.Option.captureStateLayout().varHandle(MemoryLayout.PathElement.groupElement(name))
                .withInvokeExactBehavior();
    }

    /**
     * A constant bootstrap for a character set.
     * The set of possible exceptions is the same as what may be thrown by {@code Charset#forName(String)}.
     *
     * @param lookup the caller lookup (populated by the JDK) (must not be {@code null})
     * @param name the character set name (must not be {@code null})
     * @param type the type {@code Charset.class} (must not be {@code null})
     * @return the character set corresponding to the given name (not {@code null})
     * @see Charset#forName(String)
     */
    public static Charset charset(MethodHandles.Lookup lookup, String name, Class<Charset> type) {
        if (type != Charset.class) {
            throw wrongType();
        }
        // charset lookup is not dependent on caller, so we do not need to use lookup here
        return Charset.forName(name);
    }

    /**
     * A constant bootstrap which produces a padding layout (with an optional name).
     * If the name is omitted or is equal to {@code _}, then the padding layout will not be named.
     *
     * @param lookup the caller lookup (populated by the JDK) (must not be {@code null})
     * @param name the layout name
     * @param type the type {@code PaddingLayout.class} (must not be {@code null})
     * @param size the size of the padding layout (1 or greater)
     * @return the padding layout (not {@code null})
     */
    public static PaddingLayout paddingLayout(MethodHandles.Lookup lookup, String name, Class<PaddingLayout> type, long size) {
        if (type != PaddingLayout.class) {
            throw wrongType();
        }
        PaddingLayout base = MemoryLayout.paddingLayout(size);
        if (name != null && !name.isEmpty() && !name.equals("_")) {
            base = base.withName(name);
        }
        return base;
    }

    /**
     * A constant bootstrap which produces a sequence layout (with an optional name).
     * If the name is omitted or is equal to {@code _}, then the sequence layout will not be named.
     *
     * @param lookup the caller lookup (populated by the JDK) (must not be {@code null})
     * @param name the layout name
     * @param type the type {@code SequenceLayout.class} (must not be {@code null})
     * @param count the number of elements in the layout (1 or greater)
     * @param element the layout type for the sequence's elements (must not be {@code null})
     * @return the sequence layout (not {@code null})
     */
    public static SequenceLayout sequenceLayout(MethodHandles.Lookup lookup, String name, Class<SequenceLayout> type,
            long count, MemoryLayout element) {
        if (type != SequenceLayout.class) {
            throw wrongType();
        }
        SequenceLayout base = MemoryLayout.sequenceLayout(count, element);
        if (name != null && !name.isEmpty() && !name.equals("_")) {
            base = base.withName(name);
        }
        return base;
    }

    /**
     * A constant bootstrap which produces a structure layout (with an optional name).
     * If the name is omitted or is equal to {@code _}, then the structure layout will not be named.
     *
     * @param lookup the caller lookup (populated by the JDK) (must not be {@code null})
     * @param name the layout name
     * @param type the type {@code StructLayout.class} (must not be {@code null})
     * @param elements the elements of the structure (must not be {@code null})
     * @return the structure layout (not {@code null})
     */
    public static StructLayout structLayout(MethodHandles.Lookup lookup, String name, Class<StructLayout> type,
            MemoryLayout... elements) {
        if (type != StructLayout.class) {
            throw wrongType();
        }
        StructLayout base = MemoryLayout.structLayout(elements);
        if (name != null && !name.isEmpty() && !name.equals("_")) {
            base = base.withName(name);
        }
        return base;
    }

    /**
     * A constant bootstrap which produces a union layout (with an optional name).
     * If the name is omitted or is equal to {@code _}, then the union layout will not be named.
     *
     * @param lookup the caller lookup (populated by the JDK) (must not be {@code null})
     * @param name the layout name
     * @param type the type {@code UnionLayout.class} (must not be {@code null})
     * @param elements the elements of the union (must not be {@code null})
     * @return the union layout (not {@code null})
     */
    public static UnionLayout unionLayout(MethodHandles.Lookup lookup, String name, Class<UnionLayout> type,
            MemoryLayout... elements) {
        if (type != UnionLayout.class) {
            throw wrongType();
        }
        UnionLayout base = MemoryLayout.unionLayout(elements);
        if (name != null && !name.isEmpty() && !name.equals("_")) {
            base = base.withName(name);
        }
        return base;
    }

    /**
     * A constant bootstrap which produces a naturally aligned C {@code struct} layout from the given member layouts.
     * Padding is inserted before each member as needed to satisfy its alignment, and tail padding is appended so that
     * the total byte size is a multiple of the structure's maximum alignment.
     *
     * @param lookup the caller lookup (populated by the JDK) (must not be {@code null})
     * @param name the layout name, or {@code _} for no name
     * @param type the type {@code StructLayout.class} (must not be {@code null})
     * @param elements the named member layouts in declaration order (must not be {@code null})
     * @return the naturally aligned structure layout (not {@code null})
     */
    public static StructLayout naturalStructLayout(MethodHandles.Lookup lookup, String name, Class<StructLayout> type,
            MemoryLayout... elements) {
        if (type != StructLayout.class) {
            throw wrongType();
        }
        List<MemoryLayout> padded = new ArrayList<>(elements.length * 2 + 1);
        long offset = 0L;
        long maxAlign = 1L;
        for (MemoryLayout element : elements) {
            if (element == null) {
                return null;
            }
            long align = element.byteAlignment();
            if (align > maxAlign) {
                maxAlign = align;
            }
            long rem = offset % align;
            if (rem != 0L) {
                long pad = align - rem;
                padded.add(MemoryLayout.paddingLayout(pad));
                offset += pad;
            }
            padded.add(element);
            offset += element.byteSize();
        }
        long tailRem = offset % maxAlign;
        if (tailRem != 0L) {
            padded.add(MemoryLayout.paddingLayout(maxAlign - tailRem));
        }
        StructLayout base = MemoryLayout.structLayout(padded.toArray(MemoryLayout[]::new));
        if (name != null && !name.isEmpty() && !name.equals("_")) {
            base = base.withName(name);
        }
        return base;
    }

    /**
     * A constant bootstrap which produces a C {@code union} layout from the given member layouts,
     * padded to a multiple of the union's maximum member alignment so it can be used directly in sequence layouts.
     *
     * @param lookup the caller lookup (populated by the JDK) (must not be {@code null})
     * @param name the layout name, or {@code _} for no name
     * @param type the type {@code UnionLayout.class} (must not be {@code null})
     * @param elements the named member layouts (must not be {@code null})
     * @return the union layout (not {@code null})
     */
    public static UnionLayout naturalUnionLayout(MethodHandles.Lookup lookup, String name, Class<UnionLayout> type,
            MemoryLayout... elements) {
        if (type != UnionLayout.class) {
            throw wrongType();
        }
        long maxSize = 0L;
        long maxAlign = 1L;
        for (MemoryLayout element : elements) {
            if (element == null) {
                return null;
            }
            if (element.byteSize() > maxSize) {
                maxSize = element.byteSize();
            }
            if (element.byteAlignment() > maxAlign) {
                maxAlign = element.byteAlignment();
            }
        }
        long rem = maxSize % maxAlign;
        long paddedSize = rem == 0L ? maxSize : maxSize + (maxAlign - rem);
        MemoryLayout[] all;
        if (paddedSize > maxSize) {
            all = new MemoryLayout[elements.length + 1];
            System.arraycopy(elements, 0, all, 0, elements.length);
            all[elements.length] = MemoryLayout.paddingLayout(paddedSize);
        } else {
            all = elements;
        }
        UnionLayout base = MemoryLayout.unionLayout(all);
        if (name != null && !name.isEmpty() && !name.equals("_")) {
            base = base.withName(name);
        }
        return base;
    }

    /**
     * Dynamic constant bootstrap that builds an external {@link StructLayout} from sorted
     * {@code (long offset, MemoryLayout member)} pairs, inserting exact padding gaps at runtime.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name the layout name, or {@code _} for no name
     * @param type {@code StructLayout.class} (must not be {@code null})
     * @param explicitSize explicit total struct byte size, or {@code <= 0} to derive from members and alignment
     * @param explicitAlign explicit minimum struct byte alignment, or {@code <= 0} to derive from members
     * @param offsetAndMembers alternating {@link Long} byte offsets and {@link MemoryLayout} members
     * @return the constructed {@link StructLayout}, or {@code null} if any embedded member layout is {@code null}
     */
    public static StructLayout externalStructLayout(MethodHandles.Lookup lookup, String name, Class<StructLayout> type,
            long explicitSize, long explicitAlign, Object... offsetAndMembers) {
        if (type != StructLayout.class) {
            throw wrongType();
        }
        if ((offsetAndMembers.length & 1) != 0) {
            throw new IllegalArgumentException("Expected alternating (offset, layout) pairs");
        }
        List<MemoryLayout> elements = new ArrayList<>(offsetAndMembers.length + 1);
        long cursor = 0L;
        long maxAlign = explicitAlign > 0L ? explicitAlign : 1L;
        for (int i = 0; i < offsetAndMembers.length; i += 2) {
            long offset = ((Number) offsetAndMembers[i]).longValue();
            MemoryLayout member = (MemoryLayout) offsetAndMembers[i + 1];
            if (member == null) {
                return null;
            }
            if (member.byteAlignment() > maxAlign) {
                maxAlign = member.byteAlignment();
            }
            if (offset > cursor) {
                elements.add(MemoryLayout.paddingLayout(offset - cursor));
                cursor = offset;
            } else if (offset < cursor) {
                throw new IllegalArgumentException(
                        "Overlapping member at offset " + offset + " (cursor already at " + cursor + ")");
            }
            elements.add(member);
            cursor += member.byteSize();
        }
        if (explicitSize > 0L) {
            if (explicitSize < cursor) {
                throw new IllegalArgumentException(
                        "Explicit struct size " + explicitSize + " is smaller than member end " + cursor);
            }
            if (explicitSize > cursor) {
                elements.add(MemoryLayout.paddingLayout(explicitSize - cursor));
            }
        } else {
            long tailRem = cursor % maxAlign;
            if (tailRem != 0L) {
                elements.add(MemoryLayout.paddingLayout(maxAlign - tailRem));
            }
        }
        StructLayout base = MemoryLayout.structLayout(elements.toArray(MemoryLayout[]::new));
        if (name != null && !name.isEmpty() && !name.equals("_")) {
            base = base.withName(name);
        }
        return base;
    }

    /**
     * Dynamic constant bootstrap that builds an external {@link UnionLayout} from the given member layouts
     * and optional explicit size and alignment.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name the layout name, or {@code _} for no name
     * @param type {@code UnionLayout.class} (must not be {@code null})
     * @param explicitSize explicit total union byte size, or {@code <= 0} to derive from members and alignment
     * @param explicitAlign explicit minimum union byte alignment, or {@code <= 0} to derive from members
     * @param members the union member layouts (must not be {@code null})
     * @return the constructed {@link UnionLayout}, or {@code null} if any embedded member layout is {@code null}
     */
    public static UnionLayout externalUnionLayout(MethodHandles.Lookup lookup, String name, Class<UnionLayout> type,
            long explicitSize, long explicitAlign, MemoryLayout... members) {
        if (type != UnionLayout.class) {
            throw wrongType();
        }
        long maxSize = 0L;
        long maxAlign = explicitAlign > 0L ? explicitAlign : 1L;
        for (MemoryLayout m : members) {
            if (m == null) {
                return null;
            }
            if (m.byteSize() > maxSize) {
                maxSize = m.byteSize();
            }
            if (m.byteAlignment() > maxAlign) {
                maxAlign = m.byteAlignment();
            }
        }
        long targetSize;
        if (explicitSize > 0L) {
            if (explicitSize < maxSize) {
                throw new IllegalArgumentException(
                        "Explicit union size " + explicitSize + " is smaller than largest member " + maxSize);
            }
            targetSize = explicitSize;
        } else {
            long rem = maxSize % maxAlign;
            targetSize = rem == 0L ? maxSize : maxSize + (maxAlign - rem);
        }
        MemoryLayout[] all;
        if (targetSize > maxSize) {
            all = new MemoryLayout[members.length + 1];
            System.arraycopy(members, 0, all, 0, members.length);
            all[members.length] = MemoryLayout.paddingLayout(targetSize);
        } else {
            all = members;
        }
        UnionLayout base = MemoryLayout.unionLayout(all);
        if (name != null && !name.isEmpty() && !name.equals("_")) {
            base = base.withName(name);
        }
        return base;
    }

    /**
     * Dynamic constant bootstrap to acquire the in-memory storage {@link ValueLayout} for an {@link AsType} name.
     * Unlike downcall parameter/return layouts, storage layouts never widen sub-64-bit unsigned types.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name the name for the returned value layout, or {@code _} for no name
     * @param type {@code ValueLayout.class}, provided by the JVM (must not be {@code null})
     * @param asTypeName the {@link AsType} enum constant name (must not be {@code null})
     * @return the storage value layout (not {@code null})
     */
    public static ValueLayout storageLayout(MethodHandles.Lookup lookup, String name, Class<ValueLayout> type,
            String asTypeName) {
        return storageLayout(lookup, name, type, asTypeName, -1L);
    }

    /**
     * Dynamic constant bootstrap to acquire the in-memory storage {@link ValueLayout} for an {@link AsType} name
     * with an explicit byte alignment override (for example {@code 1} for packed structures).
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name the name for the returned value layout, or {@code _} for no name
     * @param type {@code ValueLayout.class}, provided by the JVM (must not be {@code null})
     * @param asTypeName the {@link AsType} enum constant name (must not be {@code null})
     * @param alignment the byte alignment to apply, or {@code <= 0} to keep natural alignment
     * @return the storage value layout (not {@code null})
     */
    public static ValueLayout storageLayout(MethodHandles.Lookup lookup, String name, Class<ValueLayout> type,
            String asTypeName, long alignment) {
        if (type != ValueLayout.class) {
            throw wrongType();
        }
        ValueLayout base = storageLayoutOf(AsType.valueOf(asTypeName));
        if (alignment > 0L && alignment != base.byteAlignment()) {
            base = base.withByteAlignment(alignment);
        }
        if (name != null && !name.isEmpty() && !name.equals("_")) {
            base = base.withName(name);
        }
        return base;
    }

    /**
     * {@return the exact in-memory storage {@link ValueLayout} for the given {@link AsType} on the current platform}
     *
     * @param asType the native type (must not be {@code null} and must not be {@link AsType#void_})
     */
    public static ValueLayout storageLayoutOf(AsType asType) {
        Assert.checkNotNullParam("asType", asType);
        return switch (asType.name()) {
            case "stdc_char", "stdc_signed_char", "stdc_unsigned_char", "s8", "u8" -> ValueLayout.JAVA_BYTE;
            case "stdc_short", "s16" -> ValueLayout.JAVA_SHORT;
            case "stdc_unsigned_short", "u16" -> ValueLayout.JAVA_CHAR;
            case "stdc_int", "stdc_unsigned_int", "s32", "u32" -> ValueLayout.JAVA_INT;
            case "stdc_long", "stdc_unsigned_long" -> stdc_long_layout;
            case "stdc_long_long", "stdc_unsigned_long_long", "s64", "u64", "off_t" -> ValueLayout.JAVA_LONG;
            case "stdc_bool" -> ValueLayout.JAVA_BOOLEAN;
            case "stdc_wchar_t" -> stdc_wchar_storage_layout;
            case "intptr", "uintptr", "ssize_t", "size_t" -> ptr_as_int_layout;
            case "f32" -> ValueLayout.JAVA_FLOAT;
            case "f64" -> ValueLayout.JAVA_DOUBLE;
            case "ptr" -> ValueLayout.ADDRESS;
            case "void_" -> throw new IllegalArgumentException("void_ has no storage layout");
            default -> throw new IllegalArgumentException("Unknown AsType: " + asType);
        };
    }

    /**
     * Dynamic constant bootstrap which evaluates ordered {@code (condition, layout)} pairs using first-match
     * platform resolution against the current {@link OS} and {@link CPU}.
     * <p>
     * Each rule consists of a {@link String} condition followed by a {@link MemoryLayout} (or {@code null} to explicitly
     * mark the matching platform as unsupported). If no rule matches, {@code null} is returned so callers may fail fast
     * with {@link #requireLayout(MemoryLayout, String)}.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name the layout name to apply if matched, or {@code _} for no name
     * @param type the expected layout class (must be assignable to {@link MemoryLayout})
     * @param rules alternating {@code String} condition and {@code MemoryLayout} (or {@code null}) pairs
     * @return the first matched layout, or {@code null} if unsupported on the current platform
     */
    public static MemoryLayout platformLayout(MethodHandles.Lookup lookup, String name,
            Class<? extends MemoryLayout> type, Object... rules) {
        if (!MemoryLayout.class.isAssignableFrom(type)) {
            throw wrongType();
        }
        if ((rules.length & 1) != 0) {
            throw new IllegalArgumentException("Platform rules must be alternating (condition, layout) pairs");
        }
        for (int i = 0; i < rules.length; i += 2) {
            if (!(rules[i] instanceof String condition)) {
                throw new IllegalArgumentException("Expected String condition at rule index " + i);
            }
            if (matchesPlatform(condition)) {
                Object raw = rules[i + 1];
                if (raw == null) {
                    return null;
                }
                MemoryLayout candidate = (MemoryLayout) raw;
                if (name != null && !name.isEmpty() && !name.equals("_")) {
                    candidate = candidate.withName(name);
                }
                if (!type.isInstance(candidate)) {
                    throw wrongType();
                }
                return candidate;
            }
        }
        return null;
    }

    /**
     * Dynamic constant bootstrap which evaluates ordered {@code (condition, value)} pairs using first-match
     * platform resolution against the current {@link OS} and {@link CPU}.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name ignored
     * @param type {@code String.class} (must not be {@code null})
     * @param rules alternating {@code String} condition and {@code String} value pairs
     * @return the first matched value, or {@code null} if no rule matches
     */
    public static String platformString(MethodHandles.Lookup lookup, String name, Class<String> type, Object... rules) {
        if (type != String.class) {
            throw wrongType();
        }
        if ((rules.length & 1) != 0) {
            throw new IllegalArgumentException("Platform rules must be alternating (condition, value) pairs");
        }
        for (int i = 0; i < rules.length; i += 2) {
            if (!(rules[i] instanceof String condition)) {
                throw new IllegalArgumentException("Expected String condition at rule index " + i);
            }
            if (matchesPlatform(condition)) {
                return (String) rules[i + 1];
            }
        }
        return null;
    }

    /**
     * Ensure that a platform-resolved {@link MemoryLayout} is present, throwing {@link UnsupportedOperationException}
     * if the type is not supported on the current runtime platform.
     *
     * @param <L> the layout type
     * @param layout the resolved layout (may be {@code null})
     * @param typeName the human-readable structure or union name (must not be {@code null})
     * @return {@code layout} if non-null
     * @throws UnsupportedOperationException if {@code layout} is {@code null}
     */
    public static <L extends MemoryLayout> L requireLayout(L layout, String typeName) {
        if (layout == null) {
            throw new UnsupportedOperationException(
                    "Type " + typeName + " is not supported on platform " + OS.current() + "/" + CPU.host());
        }
        return layout;
    }

    /**
     * Dynamic constant bootstrap that resolves the byte offset of a named member within a {@link GroupLayout},
     * or {@code -1L} if {@code layout} is {@code null} or does not declare the member on the current platform.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param fieldName the member name (must not be {@code null})
     * @param type {@code Long.class} or {@code long.class} (must not be {@code null})
     * @param layout the enclosing group layout (may be {@code null} if platform is unsupported)
     * @return the member byte offset, or {@code -1L} if unavailable
     */
    public static long fieldOffset(MethodHandles.Lookup lookup, String fieldName, Class<Long> type, MemoryLayout layout) {
        if (type != Long.class && type != long.class) {
            throw wrongType();
        }
        if (layout instanceof GroupLayout group && hasMember(group, fieldName)) {
            return group.byteOffset(MemoryLayout.PathElement.groupElement(fieldName));
        }
        return -1L;
    }

    /**
     * Ensure that a member byte offset is valid (non-negative), throwing {@link UnsupportedOperationException}
     * if the member is not present on the current runtime platform.
     *
     * @param offset the resolved byte offset
     * @param memberDesc the human-readable member description (must not be {@code null})
     * @return {@code offset} if non-negative
     * @throws UnsupportedOperationException if {@code offset < 0}
     */
    public static long requireOffset(long offset, String memberDesc) {
        if (offset < 0L) {
            throw new UnsupportedOperationException(
                    "Member " + memberDesc + " is not available on platform " + OS.current() + "/" + CPU.host());
        }
        return offset;
    }

    private static boolean hasMember(GroupLayout group, String name) {
        for (MemoryLayout m : group.memberLayouts()) {
            if (m.name().isPresent() && m.name().get().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesPlatform(String condition) {
        if (condition == null || condition.isEmpty() || condition.equals("*")) {
            return true;
        }
        String currentOs = OS.current().name();
        String currentCpu = CPU.host().name();
        for (String clause : condition.split(";")) {
            String trimmed = clause.trim();
            if (trimmed.isEmpty() || trimmed.equals("*")) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("Invalid platform condition clause: " + trimmed);
            }
            String key = trimmed.substring(0, eq).trim();
            String spec = trimmed.substring(eq + 1).trim();
            boolean ok = switch (key) {
                case "os" -> matchesSpec(spec, currentOs);
                case "cpu" -> matchesSpec(spec, currentCpu);
                default -> throw new IllegalArgumentException("Unknown platform condition key: " + key);
            };
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesSpec(String spec, String current) {
        if (spec.isEmpty() || spec.equals("*")) {
            return true;
        }
        boolean hasPositive = false;
        boolean matchedPositive = false;
        for (String rawToken : spec.split(",")) {
            String token = rawToken.trim();
            if (token.isEmpty()) {
                continue;
            }
            if (token.startsWith("!")) {
                String excluded = token.substring(1).trim();
                if (excluded.equalsIgnoreCase(current)) {
                    return false;
                }
            } else {
                hasPositive = true;
                if (token.equals("*") || token.equalsIgnoreCase(current)) {
                    matchedPositive = true;
                }
            }
        }
        return !hasPositive || matchedPositive;
    }

    /**
     * Dynamic constant bootstrap to acquire a value layout.
     * The {@code kind} must be either a {@code ValueLayout} constant name
     * or a {@linkplain Linker#canonicalLayouts() canonical layout name}.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name the name for the returned value layout, or {@code _} for no name
     * @param type {@code ValueLayout.class}, provided by the JVM (must not be {@code null})
     * @param kind the kind (one of {@code JAVA_BYTE}, {@code JAVA_SHORT}, etc.,
     *        or {@code wchar_t}, {@code long}, etc.; must not be {@code null})
     * @return the value layout (not {@code null})
     */
    public static ValueLayout valueLayout(MethodHandles.Lookup lookup, String name, Class<ValueLayout> type, String kind) {
        if (type != ValueLayout.class) {
            throw wrongType();
        }
        ValueLayout base = switch (kind) {
            case "JAVA_BYTE" -> ValueLayout.JAVA_BYTE;
            case "JAVA_SHORT" -> ValueLayout.JAVA_SHORT;
            case "JAVA_CHAR" -> ValueLayout.JAVA_CHAR;
            case "JAVA_INT" -> ValueLayout.JAVA_INT;
            case "JAVA_LONG" -> ValueLayout.JAVA_LONG;
            case "JAVA_FLOAT" -> ValueLayout.JAVA_FLOAT;
            case "JAVA_DOUBLE" -> ValueLayout.JAVA_DOUBLE;
            case "JAVA_BOOLEAN" -> ValueLayout.JAVA_BOOLEAN;
            case "ADDRESS" -> ValueLayout.ADDRESS;
            // unaligned
            case "JAVA_SHORT_UNALIGNED" -> ValueLayout.JAVA_SHORT_UNALIGNED;
            case "JAVA_CHAR_UNALIGNED" -> ValueLayout.JAVA_CHAR_UNALIGNED;
            case "JAVA_INT_UNALIGNED" -> ValueLayout.JAVA_INT_UNALIGNED;
            case "JAVA_LONG_UNALIGNED" -> ValueLayout.JAVA_LONG_UNALIGNED;
            case "JAVA_FLOAT_UNALIGNED" -> ValueLayout.JAVA_FLOAT_UNALIGNED;
            case "JAVA_DOUBLE_UNALIGNED" -> ValueLayout.JAVA_DOUBLE_UNALIGNED;
            case "ADDRESS_UNALIGNED" -> ValueLayout.ADDRESS_UNALIGNED;
            // canonical layouts (maybe)
            default -> (ValueLayout) Linker.nativeLinker().canonicalLayouts().get(kind);
        };
        if (base == null) {
            throw new NoSuchElementException(kind);
        }
        if (name != null && !name.isEmpty() && !name.equals("_")) {
            base = base.withName(name);
        }
        return base;
    }

    /* @formatter:off */
    /**
     * Register library search paths for the caller's class.
     * When the {@link #libraryLookup(MethodHandles.Lookup, String, Class, Arena, SymbolLookup) libraryLookup}
     * bootstrap resolves a library for the caller's class, it will search these directories
     * (in order) before falling back to the standard OS library search mechanism.
     * <p>
     * This method should typically be called from a {@code static} initializer block
     * in the class that contains {@link Lib @Lib} annotations, before any native methods
     * are invoked:
     * <pre>{@code
     * @Lib("z")
     * class MyBindings {
     *     static {
     *         Bootstraps.setLibrarySearchPaths(MethodHandles.lookup(),
     *                 "/opt/homebrew/lib", "/usr/local/lib");
     *     }
     *
     *     @Link
     *     private static native String zlibVersion();
     * }
     * }</pre>
     * <p>
     * Each path must be an {@linkplain Path#isAbsolute() absolute} directory path; relative search paths
     * are rejected to prevent loading libraries relative to the current working directory.
     * The library file name (or the filename component of a relative {@code @Lib} path) is mapped
     * via {@link System#mapLibraryName(String)} when needed and resolved against each directory in turn.
     * <p>
     * The lookup must have {@linkplain MethodHandles.Lookup#hasFullPrivilegeAccess() full privilege access}
     * to prevent unauthorized code from hijacking another class's library resolution.
     *
     * @param lookup the caller's lookup, used to identify the class and verify access (must not be {@code null})
     * @param paths the absolute directory paths to search, in order (must not be {@code null} or contain {@code null} or relative paths)
     * @throws SecurityException if the lookup does not have full privilege access
     * @throws NullPointerException if any element of {@code paths} is {@code null}
     * @throws IllegalArgumentException if {@code lookup} or {@code paths} is {@code null}, or if any path is empty or not absolute
     */
    /* @formatter:on */
    public static void setLibrarySearchPaths(MethodHandles.Lookup lookup, String... paths) {
        Assert.checkNotNullParam("lookup", lookup);
        Assert.checkNotNullParam("paths", paths);
        if (!lookup.hasFullPrivilegeAccess()) {
            throw new SecurityException("Lookup must have full privilege access to set library search paths");
        }
        // Snapshot the varargs array first to prevent concurrent modification (TOCTOU) during validation
        List<String> pathList = List.of(paths);
        for (String path : pathList) {
            if (path.isEmpty() || !Path.of(path).isAbsolute()) {
                throw new IllegalArgumentException("Library search path must be absolute: " + path);
            }
        }
        librarySearchPaths.get(lookup.lookupClass()).set(pathList);
    }

    /**
     * The empty symbol lookup.
     * Always returns an empty {@code Optional}.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name ignored
     * @param type {@code SymbolLookup.class}, provided by the JVM (must not be {@code null})
     * @return the empty symbol lookup (not {@code null})
     */
    public static SymbolLookup emptySymbolLookup(MethodHandles.Lookup lookup, String name, Class<SymbolLookup> type) {
        return __ -> Optional.empty();
    }

    /**
     * The default symbol lookup.
     * Returns the lookup returned by {@link Linker#defaultLookup()}.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name ignored
     * @param type {@code SymbolLookup.class}, provided by the JVM (must not be {@code null})
     * @param next the next symbol lookup (must not be {@code null})
     * @return the default symbol lookup (not {@code null})
     */
    public static SymbolLookup defaultLookup(MethodHandles.Lookup lookup, String name, Class<SymbolLookup> type,
            SymbolLookup next) {
        if (type != SymbolLookup.class) {
            throw wrongType();
        }
        return Linker.nativeLinker().defaultLookup().or(Assert.checkNotNullParam("next", next));
    }

    /**
     * Dynamic constant bootstrap which produces the {@link SymbolLookup} for the calling class.
     * This allows the same instance to be used for all lookups in the class.
     * <p>
     * The returned symbol lookup will find symbols in libraries loaded by the caller's class loader,
     * and also symbols in the given delegate symbol lookup.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name ignored
     * @param type {@code SymbolLookup.class}, provided by the JVM (must not be {@code null})
     * @param next the next symbol lookup (must not be {@code null})
     * @return the symbol lookup (not {@code null})
     */
    public static SymbolLookup loaderLookup(MethodHandles.Lookup lookup, String name, Class<SymbolLookup> type,
            SymbolLookup next) {
        if (type != SymbolLookup.class) {
            throw wrongType();
        }
        // use a method handle here so that we can call {@code loaderLookup} on behalf of the caller
        MethodHandle loaderLookup;
        try {
            loaderLookup = lookup.findStatic(SymbolLookup.class, "loaderLookup", MethodType.methodType(SymbolLookup.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            throw toError(e);
        }
        SymbolLookup loader;
        try {
            loader = (SymbolLookup) loaderLookup.invokeExact();
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new UndeclaredThrowableException(e);
        }
        return loader.or(next);
    }

    /**
     * Dynamic constant bootstrap which produces the {@link SymbolLookup} for the named library with an automatic arena.
     * The same instance may be used for all lookups in the class.
     * <p>
     * The returned symbol lookup will find symbols in the named library,
     * and also symbols in the given delegate symbol lookup.
     * <p>
     * If the {@code name} is an {@linkplain Path#isAbsolute() absolute path}, it is loaded directly
     * without applying {@link System#mapLibraryName(String)} and without consulting registered
     * {@linkplain #setLibrarySearchPaths(MethodHandles.Lookup, String...) search paths}.
     * <p>
     * If the {@code name} is already a library file name (or ends with a library file name), that is,
     * if the file name ends with {@code .so}, {@code .dylib} (case-insensitive) or {@code .dll} (case-insensitive),
     * or contains {@code .so.} (a versioned shared library such as {@code libz.so.1}),
     * it is used as given instead of the result of {@link System#mapLibraryName(String)}.
     * <p>
     * If the {@code name} is a relative path containing directory components (such as {@code sub/z}),
     * only the file name component is mapped and it is resolved strictly against the caller's registered
     * {@linkplain #setLibrarySearchPaths(MethodHandles.Lookup, String...) library search paths};
     * it is never resolved against the current working directory.
     * Otherwise, if the caller's class has registered search paths,
     * each directory is tried in order before falling back
     * to the standard OS library search mechanism.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name the library name, relative path, or absolute path (must not be {@code null} or empty)
     * @param type {@code SymbolLookup.class}, provided by the JVM (must not be {@code null})
     * @param arena the arena to use for the returned symbols (must not be {@code null})
     * @param next the next symbol lookup (must not be {@code null})
     * @return the symbol lookup (not {@code null})
     */
    public static SymbolLookup libraryLookup(MethodHandles.Lookup lookup, String name, Class<SymbolLookup> type, Arena arena,
            SymbolLookup next) {
        if (type != SymbolLookup.class) {
            throw wrongType();
        }
        Assert.checkNotNullParam("name", name);
        Assert.checkNotEmptyParam("name", name);
        Assert.checkNotNullParam("arena", arena);
        // absolute path: load directly, skip name mapping and search paths
        Path asPath = Path.of(name);
        if (asPath.isAbsolute()) {
            MethodHandle pathLibLookup = findLibraryLookup(lookup, Path.class);
            SymbolLookup symLookup;
            try {
                symLookup = (SymbolLookup) pathLibLookup.invokeExact(asPath, arena);
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new UndeclaredThrowableException(e);
            }
            return symLookup.or(next);
        }
        // check for registered search paths on the caller's class; map only the filename component
        Path fileNamePath = asPath.getFileName();
        String fileName = fileNamePath != null ? fileNamePath.toString() : name;
        String mappedFile = isLibraryFileName(fileName) ? fileName : System.mapLibraryName(fileName);
        Path parent = asPath.getParent();
        Path relPath = parent == null ? Path.of(mappedFile) : parent.resolve(mappedFile);
        List<String> searchPaths = librarySearchPaths.get(lookup.lookupClass()).get();
        if (searchPaths != null && !searchPaths.isEmpty()) {
            MethodHandle pathLibLookup = findLibraryLookup(lookup, Path.class);
            for (String dir : searchPaths) {
                Path libPath = Path.of(dir).resolve(relPath);
                try {
                    SymbolLookup symLookup = (SymbolLookup) pathLibLookup.invokeExact(libPath, arena);
                    return symLookup.or(next);
                } catch (IllegalArgumentException ignored) {
                    // library not loadable from this path; try next
                } catch (RuntimeException | Error e) {
                    throw e;
                } catch (Throwable e) {
                    throw new UndeclaredThrowableException(e);
                }
            }
        }
        // relative paths with directory components must not fall back to CWD-relative OS lookup
        if (parent != null) {
            throw new IllegalArgumentException(
                    "Cannot open relative library path '" + name + "': not found in registered library search paths"
                            + (searchPaths == null ? " (no search paths registered for " + lookup.lookupClass().getName() + ")"
                                    : " " + searchPaths));
        }
        // fall back to the standard OS library search mechanism
        MethodHandle stringLibLookup = findLibraryLookup(lookup, String.class);
        SymbolLookup symLookup;
        try {
            symLookup = (SymbolLookup) stringLibLookup.invokeExact(mappedFile, arena);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new UndeclaredThrowableException(e);
        }
        return symLookup.or(next);
    }

    private static MethodHandle findLibraryLookup(final MethodHandles.Lookup lookup, final Class<?> argType) {
        try {
            return lookup.findStatic(SymbolLookup.class, "libraryLookup",
                    MethodType.methodType(SymbolLookup.class, argType, Arena.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            throw toError(e);
        }
    }

    private static boolean isLibraryFileName(String name) {
        return endsWithIgnoreCase(name, ".dylib")
                || endsWithIgnoreCase(name, ".dll")
                || name.endsWith(".so")
                || name.contains(".so.");
    }

    private static boolean endsWithIgnoreCase(String s, String suffix) {
        int len = suffix.length();
        return s.length() >= len && s.regionMatches(true, s.length() - len, suffix, 0, len);
    }

    /**
     * Dynamic constant bootstrap which produces the {@link SymbolLookup} for the named library with an automatic arena.
     * This is the same as {@link #libraryLookup(MethodHandles.Lookup, String, Class, Arena, SymbolLookup)},
     * except that the library name is given as a static argument, so that it may contain characters
     * which are not valid in the name of a dynamic constant, such as the {@code /} of an absolute path.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param ignored the constant name, provided by the JVM (ignored)
     * @param type {@code SymbolLookup.class}, provided by the JVM (must not be {@code null})
     * @param name the library name or absolute path (must not be {@code null} or empty)
     * @param arena the arena to use for the returned symbols (must not be {@code null})
     * @param next the next symbol lookup (must not be {@code null})
     * @return the symbol lookup (not {@code null})
     */
    public static SymbolLookup libraryLookup(MethodHandles.Lookup lookup, String ignored, Class<SymbolLookup> type,
            String name, Arena arena, SymbolLookup next) {
        return libraryLookup(lookup, name, type, arena, next);
    }

    /**
     * An invoke-dynamic bootstrap which links a symbol and returns its address as a constant.
     * If the symbol is not found, every invocation will throw an {@link UnsatisfiedLinkError}.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param name the name of the symbol to link (must not be {@code null})
     * @param type {@code ()Ljava/lang/foreign/MemorySegment;}, provided by the JVM (must not be {@code null})
     * @param symbolLookup a valid symbol lookup (must not be {@code null})
     * @return a call site which either returns the linked symbol or throws an error (not {@code null})
     */
    public static CallSite linkSymbol(MethodHandles.Lookup lookup, String name, MethodType type, SymbolLookup symbolLookup) {
        if (type.parameterCount() != 0 || type.returnType() != MemorySegment.class) {
            throw wrongType();
        }
        // not caller-sensitive
        Optional<MemorySegment> result = symbolLookup.find(name);
        MethodHandle mh;
        if (result.isPresent()) {
            mh = MethodHandles.constant(MemorySegment.class, result.get());
        } else {
            mh = doThrow.bindTo(name).asType(type);
        }
        return new ConstantCallSite(mh);
    }

    /* @formatter:off */
    /**
     * Invoke-dynamic bootstrap which invokes a downcall method handle.
     * The returned method handle accepts the symbol address as a {@link MemorySegment},
     * an optional {@link MemorySegment} for captured call state if the corresponding flag(s) are given,
     * and one argument for each supplied argument type.
     * The return type of the returned method corresponds to the given return type specification.
     * The Java types given should either be equal in size or be wider than the value layout size (on every platform)
     * in order to guarantee that no so-called "garbage bits" are sent in to the native method.
     * <p>
     * The descriptor string is structured as follows:
     * <pre><code>
    descriptor := flag* '(' type* ('~' type*)? ')' retType

    flag := 'e' | 'E' | 'W' | 'r' | 'R'

    type := 'u' intType | 's' intType | 'e' | 'c' | 'w' | '*' | 'F' | 'D' | 'Z' | 'G'

    retType := type | 'V'

    intType := 'B' | 'S' | 'I' | 'J' | 'c' | 's' | 'i' | 'l' | '*'
     * </code></pre>
     * The following flags are recognized:
     * <ul>
     * <li>{@code e} - indicate that {@code errno} shall be captured</li>
     * <li>{@code E} - indicate that {@code LastError} shall be captured</li>
     * <li>{@code W} - indicate that {@code WSALastError} shall be captured</li>
     * <li>{@code r} - indicate that the call is {@linkplain Linker.Option#critical(boolean) critical}</li>
     * <li>{@code R} - indicate that the call is {@linkplain Linker.Option#critical(boolean) critical} and may access the Java
     * heap directly</li>
     * </ul>
     * A {@code ~} between two types marks the start of the variadic arguments of a
     * {@linkplain Linker.Option#firstVariadicArg(int) variadic} function; at the end of the type list it marks a
     * variadic function called with no variadic arguments.
     * The following descriptor type sequences are recognized:
     * <ul>
     * <li>{@code uB} - unsigned {@code byte} (one byte)</li>
     * <li>{@code uS} - unsigned {@code short} (aka {@code char}) (two bytes)</li>
     * <li>{@code uI} - unsigned {@code int} (four bytes)</li>
     * <li>{@code uJ} - unsigned {@code long} (eight bytes) (this is also the type used for C {@code unsigned long long})</li>
     * <li>{@code uc} - C {@code unsigned char} (one byte)</li>
     * <li>{@code us} - C {@code unsigned short} (size is platform-specific)</li>
     * <li>{@code ui} - C {@code unsigned int} (size is platform-specific)</li>
     * <li>{@code ul} - C {@code unsigned long} (size is platform-specific)</li>
     * <li>{@code u*} - unsigned pointer-sized integer (four or eight bytes)</li>
     * <li>{@code sB} - signed {@code byte} (one byte)</li>
     * <li>{@code sS} - signed {@code short} (two bytes)</li>
     * <li>{@code sI} - signed {@code int} (four bytes)</li>
     * <li>{@code sJ} - signed {@code long} (eight bytes) (this is also the type used for C {@code long long})</li>
     * <li>{@code sc} - C {@code signed char} (one byte)</li>
     * <li>{@code ss} - C {@code short} (size is platform-specific)</li>
     * <li>{@code si} - C {@code int} (size is platform-specific)</li>
     * <li>{@code sl} - C {@code long} (size is platform-specific)</li>
     * <li>{@code s*} - signed pointer-sized integer (four or eight bytes)</li>
     * <li>{@code e} - the integer type corresponding to C {@code errno_t}</li>
     * <li>{@code c} - C {@code char} (one byte; signedness is platform-specific)</li>
     * <li>{@code w} - C {@code wchar_t} (size and signedness is platform-specific; use {@code int} for this type)</li>
     * <li>{@code *} - a pointer/address value</li>
     * <li>{@code F} - a 32-bit floating-point value (Java and C {@code float})</li>
     * <li>{@code D} - a 64-bit floating-point value (Java and C {@code double})</li>
     * <li>{@code Z} - a {@code boolean} (equivalent to C {@code _Bool/bool})</li>
     * <li>{@code G} - a by-value C {@code struct} or {@code union} ({@link GroupLayout}, passed via bootstrap args)</li>
     * </ul>
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param descStr the native descriptor string (must not be {@code null})
     * @param type the method type corresponding to the downcall handle, provided by the JVM (must not be {@code null})
     * @return a call site which invokes the downcall (not {@code null})
     */
    /* @formatter:on */
    public static CallSite downcall(MethodHandles.Lookup lookup, String descStr, MethodType type) {
        return downcall(lookup, descStr, type, NO_LAYOUTS);
    }

    /**
     * Invoke-dynamic bootstrap which invokes a downcall method handle, accepting one {@link GroupLayout}
     * bootstrap argument for each {@code 'G'} descriptor entry (in parameter order, followed by return if applicable).
     * When the return type is {@code 'G'}, the call site accepts a {@link SegmentAllocator} immediately after the
     * target function {@link MemorySegment} (and before any captured call-state {@link MemorySegment}).
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param descStr the native descriptor string (must not be {@code null})
     * @param type the method type corresponding to the downcall handle, provided by the JVM (must not be {@code null})
     * @param groupLayouts the group layouts corresponding to {@code 'G'} entries in {@code descStr}
     * @return a call site which invokes the downcall (not {@code null})
     */
    public static CallSite downcall(MethodHandles.Lookup lookup, String descStr, MethodType type,
            MemoryLayout... groupLayouts) {
        MethodHandle handle;
        // the descriptors for downcall handles are indy-hostile, so map them more nicely
        boolean critical = false;
        boolean criticalHeap = false;
        boolean captureErrno = false;
        boolean captureLastError = false;
        boolean captureWSALastError = false;
        int variadic = -1;
        int argStart = -1;
        // always accept the function pointer as the first argument
        int argCount = 1;
        int groupCount = 0;
        // initial scan & validation: flag* '(' type* ('~' type*)? ')' retType
        int nameLen = descStr.length();
        int h = 0;
        while (h < nameLen) {
            char ch = descStr.charAt(h);
            if (ch == '(') {
                h++;
                argStart = h;
                break;
            }
            switch (ch) {
                case 'e' -> captureErrno = true;
                case 'E' -> captureLastError = true;
                case 'W' -> captureWSALastError = true;
                case 'r' -> critical = true;
                case 'R' -> criticalHeap = true;
                default -> throw invalidDesc(descStr);
            }
            h++;
        }
        if (argStart == -1) {
            throw invalidDesc(descStr);
        }
        while (h < nameLen && descStr.charAt(h) != ')') {
            if (descStr.charAt(h) == '~') {
                if (variadic >= 0) {
                    throw invalidDesc(descStr);
                }
                // argCount includes the function pointer, which has no layout
                variadic = argCount - 1;
                h++;
            } else {
                if (descStr.charAt(h) == 'G') {
                    groupCount++;
                }
                h = scanDescType(descStr, h, false);
                if (h < 0) {
                    throw invalidDesc(descStr);
                }
                argCount++;
            }
        }
        // require closing ')', followed by exactly one return type consuming the rest of the string
        if (h >= nameLen || scanDescType(descStr, h + 1, true) != nameLen) {
            throw invalidDesc(descStr);
        }
        boolean hasGroupReturn = descStr.charAt(h + 1) == 'G';
        if (hasGroupReturn) {
            groupCount++;
            argCount++;
        }
        if (groupLayouts == null || groupLayouts.length != groupCount) {
            throw new IllegalArgumentException(
                    "Expected " + groupCount + " group layout(s) for " + descStr + ", got "
                            + (groupLayouts == null ? 0 : groupLayouts.length));
        }
        for (MemoryLayout gl : groupLayouts) {
            if (gl == null) {
                return new ConstantCallSite(throwUnsupportedHandle(
                        "Type is not supported on platform " + OS.current() + "/" + CPU.host(), type));
            }
            if (!(gl instanceof GroupLayout)) {
                throw new IllegalArgumentException("Expected GroupLayout for 'G' descriptor entry, got " + gl);
            }
        }

        int size = 0;
        if (critical || criticalHeap) {
            size++;
        }
        int capture = 0;
        if (captureErrno) {
            capture++;
        }
        if (captureLastError) {
            capture++;
        }
        if (captureWSALastError) {
            capture++;
        }
        if (capture != 0) {
            size++;
            argCount++;
        }
        if (type.parameterCount() != argCount) {
            throw new WrongMethodTypeException(
                    "Incompatible parameter count (expected " + argCount + " for " + descStr + " but got "
                            + type.parameterCount() + ")");
        }
        if (variadic >= 0) {
            size++;
        }
        Linker.Option[] options = size == 0 ? NO_OPTIONS : new Linker.Option[size];
        int i = 0;
        if (criticalHeap) {
            options[i++] = Linker.Option.critical(true);
        } else if (critical) {
            options[i++] = Linker.Option.critical(false);
        }
        if (capture != 0) {
            String[] array = new String[capture];
            int j = 0;
            if (captureErrno) {
                array[j++] = "errno";
            }
            if (captureLastError) {
                array[j++] = "GetLastError";
            }
            if (captureWSALastError) {
                array[j] = "WSAGetLastError";
            }
            options[i++] = Linker.Option.captureCallState(array);
        }
        if (variadic >= 0) {
            options[i] = Linker.Option.firstVariadicArg(variadic);
        }
        boolean isVar = false;
        // skip the param for the symbol
        int param = 1;
        // Count integer/pointer ABI arguments (floating-point args use separate vector registers on AAPCS64/SysV).
        int intArgIndex = 0;
        int gIdx = 0;
        List<MemoryLayout> layouts = new ArrayList<>(argCount);
        List<MethodHandle> convs = new ArrayList<>(argCount);
        MethodHandle returnConv = null;
        // first, the symbol
        convs.add(null);
        // next, segment allocator for GroupLayout return (if any; Linker places this right after symbol)
        if (hasGroupReturn) {
            convs.add(null);
            if (type.parameterType(param++) != SegmentAllocator.class) {
                throw new IllegalArgumentException("Group return allocator argument type must be SegmentAllocator");
            }
        }
        // next, capture (if any)
        if (capture > 0) {
            convs.add(null);
            if (type.parameterType(param++) != MemorySegment.class) {
                throw new IllegalArgumentException("Capture argument type must be MemorySegment");
            }
        }
        // finally, actual parameters
        boolean hasParamConv = false;
        for (int k = argStart; k < nameLen;) {
            switch (descStr.charAt(k)) {
                case '~' -> {
                    // marker, not an argument
                    isVar = true;
                    k++;
                }
                case ')' -> {
                    // return type
                    FunctionDescriptor desc;
                    k++;
                    switch (descStr.charAt(k)) {
                        case 'V' -> {
                            if (type.returnType() != void.class) {
                                throw new IllegalArgumentException("Return type mismatch");
                            }
                            desc = FunctionDescriptor.ofVoid(layouts.toArray(MemoryLayout[]::new));
                            k++;
                        }
                        case 'G' -> {
                            if (type.returnType() != void.class && type.returnType() != MemorySegment.class) {
                                throw new IllegalArgumentException(
                                        "Group return Java type must be MemorySegment or void, got " + type.returnType());
                            }
                            desc = FunctionDescriptor.of(groupLayouts[gIdx++], layouts.toArray(MemoryLayout[]::new));
                            k++;
                        }
                        default -> {
                            if (type.returnType() != void.class) {
                                // convert the type
                                returnConv = outputConvOf(lookup, descStr, k, type.returnType());
                            }
                            desc = FunctionDescriptor.of(returnLayoutOf(descStr, k), layouts.toArray(MemoryLayout[]::new));
                            k += charCount(descStr, k);
                        }
                    }
                    if (k < nameLen) {
                        // extra chars
                        throw invalidDesc(descStr);
                    }
                    // call downcallHandle(...) on behalf of the caller, to satisfy security checks
                    MethodHandle linkDowncallHandle;
                    try {
                        linkDowncallHandle = lookup.findVirtual(Linker.class, "downcallHandle",
                                MethodType.methodType(MethodHandle.class, FunctionDescriptor.class, Linker.Option[].class));
                    } catch (NoSuchMethodException | IllegalAccessException e) {
                        throw toError(e);
                    }
                    try {
                        handle = (MethodHandle) linkDowncallHandle.invokeExact(Linker.nativeLinker(), desc, options);
                    } catch (RuntimeException | Error e) {
                        throw e;
                    } catch (Throwable e) {
                        throw new UndeclaredThrowableException(e);
                    }
                    MethodType downcallType = handle.type();
                    int cnt = downcallType.parameterCount();
                    if (cnt != type.parameterCount()) {
                        throw wrongType(type, downcallType);
                    }
                    // perform explicit cast to requested type (if needed)
                    if (hasParamConv) {
                        handle = MethodHandles.filterArguments(handle, 0, convs.toArray(MethodHandle[]::new));
                    }
                    if (returnConv != null) {
                        handle = MethodHandles.filterReturnValue(handle, returnConv);
                    }
                    if (fillErrno && captureErrno) {
                        // special case: add errno-resetting hook via caller's lookup so io.smallrye.ffm needs no native access
                        MethodHandle rawErrnoFn;
                        MethodHandle reinterpret4;
                        try {
                            rawErrnoFn = ((MethodHandle) linkDowncallHandle.invokeExact(Linker.nativeLinker(),
                                    FunctionDescriptor.of(ValueLayout.ADDRESS), CRITICAL_FALSE_OPTIONS)).bindTo(errnoSym);
                            reinterpret4 = MethodHandles.insertArguments(
                                    lookup.findVirtual(MemorySegment.class, "reinterpret",
                                            MethodType.methodType(MemorySegment.class, long.class)),
                                    1, 4L);
                        } catch (NoSuchMethodException | IllegalAccessException e) {
                            throw toError(e);
                        } catch (RuntimeException | Error e) {
                            throw e;
                        } catch (Throwable e) {
                            throw new UndeclaredThrowableException(e);
                        }
                        MethodHandle errnoPtr = MethodHandles.filterReturnValue(rawErrnoFn, reinterpret4);
                        MethodHandle fill = MethodHandles.insertArguments(staticMethod(Bootstraps.class, "fillErrno",
                                "(Ljava/lang/foreign/MemorySegment;Ljava/lang/invoke/MethodHandle;)Ljava/lang/foreign/MemorySegment;",
                                false), 1, errnoPtr);
                        handle = MethodHandles.collectArguments(handle, hasGroupReturn ? 2 : 1, fill);
                    }
                    if (type.returnType() == void.class && handle.type().returnType() != void.class) {
                        // discard native return value when Java method is declared void
                        handle = handle.asType(handle.type().changeReturnType(void.class));
                    }
                    if (handle.type().equals(type)) {
                        return new ConstantCallSite(handle);
                    } else {
                        throw new IllegalArgumentException(
                                "Return type mismatch\n\t\tExpected: " + type + "\n\t\tWas: " + handle.type());
                    }
                }
                default -> {
                    char descChar = descStr.charAt(k);
                    MemoryLayout layout = descChar == 'G'
                            ? groupLayouts[gIdx++]
                            : paramLayoutOf(descStr, k, isVar, intArgIndex);
                    Class<?> paramType = type.parameterType(param);
                    MethodHandle conv;
                    if (descChar == 'G') {
                        if (paramType != MemorySegment.class) {
                            throw invalidTypeForDescType(descStr, k, paramType);
                        }
                        conv = null;
                    } else {
                        conv = inputConvOf(descStr, k, paramType, isVar, intArgIndex);
                        if (conv != null && conv.type().parameterType(0) != paramType) {
                            // the conversion takes a supertype of the parameter type (e.g. NativeIntValued)
                            conv = conv.asType(conv.type().changeParameterType(0, paramType));
                        }
                    }
                    k += charCount(descStr, k);
                    if (conv != null) {
                        hasParamConv = true;
                    }
                    layouts.add(layout);
                    convs.add(conv);
                    param++;
                    if (descChar != 'F' && descChar != 'D') {
                        intArgIndex++;
                    }
                }
            }
        }
        throw invalidDesc(descStr);
    }

    /**
     * A constant bootstrap which returns an {@linkplain Arena#ofAuto automatic arena}.
     * The arena is garbage-collected with the class containing it.
     *
     * @param lookup the lookup (must not be {@code null})
     * @param ignored ignored
     * @param type the type (must be {@code Arena.class}
     * @return the arena (not {@code null})
     */
    public static Arena autoArena(Lookup lookup, String ignored, Class<Arena> type) {
        if (type != Arena.class) {
            throw wrongType();
        }
        return Arena.ofAuto();
    }

    /**
     * Copy an array of {@link MemorySegment} addresses into a newly allocated native segment.
     * The resulting segment has size {@code array.length * ADDRESS.byteSize()} and contains
     * one {@link ValueLayout#ADDRESS ADDRESS}-sized slot per element, each holding the address
     * of the corresponding array element.
     * <p>
     * This method is called from generated bytecode for {@code MemorySegment[]} parameters
     * annotated with {@link In @In}.
     *
     * @param allocator the segment allocator to use (must not be {@code null})
     * @param array the source array of memory segments, or {@code null} to pass {@code NULL}
     *        (non-null array elements must be native segments)
     * @return a native segment containing the addresses of all array elements, or {@link MemorySegment#NULL}
     *         if {@code array} is {@code null} (not {@code null})
     */
    public static MemorySegment copySegmentArrayToNative(SegmentAllocator allocator, MemorySegment[] array) {
        if (array == null) {
            return MemorySegment.NULL;
        }
        MemorySegment segment = allocator.allocate(ValueLayout.ADDRESS, array.length);
        for (int i = 0; i < array.length; i++) {
            segment.setAtIndex(ValueLayout.ADDRESS, i, array[i]);
        }
        return segment;
    }

    /**
     * Copy an array of {@link MemorySegment} struct pointers into a newly allocated native segment,
     * mapping {@code null} array elements to {@link MemorySegment#NULL}.
     *
     * @param allocator the segment allocator to use (must not be {@code null})
     * @param array the source array of segments, or {@code null} to pass {@code NULL}
     * @return a native segment containing the addresses of all array elements, or {@link MemorySegment#NULL}
     *         if {@code array} is {@code null} (not {@code null})
     */
    public static MemorySegment copyStructArrayToNative(SegmentAllocator allocator, MemorySegment[] array) {
        if (array == null) {
            return MemorySegment.NULL;
        }
        MemorySegment segment = allocator.allocate(ValueLayout.ADDRESS, array.length);
        for (int i = 0; i < array.length; i++) {
            MemorySegment elem = array[i];
            segment.setAtIndex(ValueLayout.ADDRESS, i, elem == null ? MemorySegment.NULL : elem);
        }
        return segment;
    }

    /**
     * Validate a {@link Return @Return} destination buffer against the target structure or union layout.
     *
     * @param dest the destination buffer segment (must not be {@code null})
     * @param layout the target structure or union layout (may be {@code null} if unsupported on this platform)
     * @param typeName the human-readable structure or union name (must not be {@code null})
     * @return {@code dest} if valid
     * @throws UnsupportedOperationException if {@code layout} is {@code null}
     * @throws IllegalArgumentException if {@code dest.byteSize() < layout.byteSize()}
     */
    public static MemorySegment validateReturnBuffer(MemorySegment dest, MemoryLayout layout, String typeName) {
        MemoryLayout req = requireLayout(layout, typeName);
        Assert.checkNotNullParam("dest", dest);
        if (dest.byteSize() < req.byteSize()) {
            throw new IllegalArgumentException(
                    "Return buffer for " + typeName + " is too small: expected at least " + req.byteSize()
                            + " bytes, got " + dest.byteSize());
        }
        return dest;
    }

    /**
     * Copy addresses from a native segment back into a {@link MemorySegment} array.
     * Each {@link ValueLayout#ADDRESS ADDRESS}-sized slot in the native segment is read
     * and stored as a zero-length {@link MemorySegment} in the corresponding array position.
     * <p>
     * This method is called from generated bytecode for {@code MemorySegment[]} parameters
     * annotated with {@link Out @Out}.
     *
     * @param segment the native segment containing addresses to read (must not be {@code null})
     * @param array the destination array to populate, or {@code null} (no-op)
     */
    public static void copySegmentArrayFromNative(MemorySegment segment, MemorySegment[] array) {
        if (array == null) {
            return;
        }
        for (int i = 0; i < array.length; i++) {
            array[i] = segment.getAtIndex(ValueLayout.ADDRESS, i);
        }
    }

    /**
     * Copy a {@link String} array into a newly allocated native array of C strings.
     * The result has one {@link ValueLayout#ADDRESS ADDRESS}-sized slot per element, holding the address of a
     * {@code NUL}-terminated copy of the element, or {@code NULL} for a {@code null} element,
     * followed by one more slot which is always {@code NULL}, so that the array can be passed both to functions which
     * take its length and to functions which expect a {@code NULL}-terminated array (like {@code argv}).
     * The strings are allocated from the same allocator.
     * <p>
     * This method is called from generated bytecode for {@code String[]} parameters
     * which are not annotated with {@link Out @Out} only.
     *
     * @param allocator the segment allocator to use (must not be {@code null})
     * @param array the source array, or {@code null} to pass {@code NULL}
     * @param charset the character set of the strings (must not be {@code null})
     * @return a native segment containing the addresses of the copied strings, or {@link MemorySegment#NULL}
     *         if {@code array} is {@code null} (not {@code null})
     */
    public static MemorySegment copyStringArrayToNative(SegmentAllocator allocator, String[] array, Charset charset) {
        if (array == null) {
            return MemorySegment.NULL;
        }
        MemorySegment segment = allocator.allocate(ValueLayout.ADDRESS, array.length + 1L);
        for (int i = 0; i < array.length; i++) {
            String str = array[i];
            segment.setAtIndex(ValueLayout.ADDRESS, i, str == null ? MemorySegment.NULL : allocator.allocateFrom(str, charset));
        }
        segment.setAtIndex(ValueLayout.ADDRESS, array.length, MemorySegment.NULL);
        return segment;
    }

    private static IllegalArgumentException invalidDesc(final String name) {
        return new IllegalArgumentException("Invalid native descriptor: " + name);
    }

    /**
     * Validate and advance past one descriptor type element at {@code offs}.
     *
     * @param desc the native descriptor string
     * @param offs the starting index of the type element
     * @param allowVoid {@code true} if {@code 'V'} (void return) is allowed
     * @return the index immediately after the element, or {@code -1} if invalid
     */
    private static int scanDescType(String desc, int offs, boolean allowVoid) {
        int len = desc.length();
        if (offs >= len) {
            return -1;
        }
        return switch (desc.charAt(offs)) {
            case 'u', 's' -> {
                if (offs + 1 >= len) {
                    yield -1;
                }
                yield switch (desc.charAt(offs + 1)) {
                    case 'B', 'S', 'I', 'J', 'c', 's', 'i', 'l', '*' -> offs + 2;
                    default -> -1;
                };
            }
            case 'e', 'c', 'w', '*', 'Z', 'F', 'D', 'G' -> offs + 1;
            case 'V' -> allowVoid ? offs + 1 : -1;
            default -> -1;
        };
    }

    private static int charCount(String desc, int offs) {
        return switch (desc.charAt(offs)) {
            case 'u', 's' -> 2;
            default -> 1;
        };
    }

    private static final ValueLayout stdc_long_layout;
    private static final ValueLayout stdc_unsigned_long_param_layout;
    private static final ValueLayout stdc_unsigned_long_return_layout;
    private static final ValueLayout stdc_char_layout;
    private static final ValueLayout stdc_char_stack_param_layout;
    private static final ValueLayout stdc_wchar_storage_layout;
    private static final ValueLayout stdc_wchar_param_layout;
    private static final ValueLayout stdc_wchar_return_layout;
    private static final ValueLayout ptr_as_int_layout;
    private static final ValueLayout u8_stack_param_layout;
    private static final ValueLayout u32_param_layout;
    private static final ValueLayout u32_return_layout;
    private static final boolean stdc_long_is_64bit;
    private static final boolean cpu_is_64bit = CPU.host().pointerSizeBits() == 64;
    /**
     * Darwin ARM64 diverges from standard AAPCS64 in two ways relevant to unsigned sub-64-bit parameters:
     * (1) fixed arguments beyond the 8 integer registers (x0..x7) are packed on the stack at their natural
     * byte/halfword/word size and alignment instead of being padded to 8-byte slots; and
     * (2) for register arguments narrower than 32 bits (such as {@code uint8_t}), the callee relies on the
     * caller having zero-extended the value to 32 bits in {@code w0..w7}.
     */
    private static final boolean darwin_aarch64 = OS.current() == OS.MAC && CPU.host() == CPU.aarch64;
    /**
     * Whether 32-bit unsigned integer parameters ({@code u32}) should be passed using {@link ValueLayout#JAVA_LONG}
     * with explicit zero-extension so upper register/stack bits are guaranteed zero before JDK adds unsigned layouts.
     * <p>
     * Excluded on:
     * <ul>
     * <li>32-bit CPUs, where registers and pointers are 32 bits;</li>
     * <li>Darwin AArch64, where fixed stack arguments pack at 4 bytes (using {@code JAVA_LONG} would shift stack offsets)
     * and writing {@code w0..w7} via {@code JAVA_INT} already clears bits 32–63 in hardware;</li>
     * <li>RISC-V 64 (LP64), whose ABI requires 32-bit unsigned values in 64-bit registers to be sign-extended rather
     * than zero-extended.</li>
     * </ul>
     * On other 64-bit ABIs (SysV x86_64, Windows x64, Linux AArch64, PPC64, s390x), stack slots are always at least
     * 8 bytes wide, so widening inputs to {@code JAVA_LONG} preserves stack layout while preventing garbage upper bits.
     */
    private static final boolean u32_param_uses_64bit = cpu_is_64bit && !darwin_aarch64 && CPU.host() != CPU.riscv;
    static final boolean stdc_char_is_signed;
    static final boolean stdc_wchar_is_signed;
    private static final boolean stdc_wchar_is_32bit;

    static {
        Map<String, MemoryLayout> layouts = Linker.nativeLinker().canonicalLayouts();
        stdc_long_layout = (ValueLayout) layouts.get("long");
        stdc_long_is_64bit = stdc_long_layout.byteSize() == 8;
        stdc_char_is_signed = switch (CPU.host()) {
            case riscv -> false;
            case wasm32, x86, x64 -> true;
            case arm, aarch64, ppc, ppc32 -> switch (OS.current()) {
                case MAC -> true;
                default -> false;
            };
            default -> switch (OS.current()) {
                case Z -> false;
                default -> true;
            };
        };
        ValueLayout stdc_wchar_layout = (ValueLayout) layouts.get("wchar_t");
        stdc_wchar_storage_layout = stdc_wchar_layout;
        // On Darwin AArch64, non-variadic sub-8-byte args spilled to the stack pack at 1 byte; other ABIs pad stack
        // slots, so u8 stays zero-extended in JAVA_INT.
        u8_stack_param_layout = darwin_aarch64 ? ValueLayout.JAVA_BYTE : ValueLayout.JAVA_INT;
        stdc_char_layout = stdc_char_is_signed ? ValueLayout.JAVA_BYTE : ValueLayout.JAVA_INT;
        stdc_char_stack_param_layout = stdc_char_is_signed ? ValueLayout.JAVA_BYTE : u8_stack_param_layout;
        stdc_wchar_is_32bit = stdc_wchar_layout.byteSize() == 4;
        // wchar_t is 16-bit unsigned on Windows/AIX32/z/OS, 32-bit unsigned on ARM/AArch64 (except macOS) and AIX64,
        // and 32-bit signed on macOS, x86/x86_64, PPC, RISC-V, and s390x Linux.
        stdc_wchar_is_signed = switch (OS.current()) {
            case WINDOWS, AIX, Z -> false;
            case MAC -> true;
            default -> switch (CPU.host()) {
                case arm, aarch64 -> false;
                default -> true;
            };
        };
        // Pointer-sized integers (intptr_t/ssize_t and uintptr_t/size_t) always match the CPU pointer width.
        ptr_as_int_layout = cpu_is_64bit ? ValueLayout.JAVA_LONG : ValueLayout.JAVA_INT;
        u32_param_layout = u32_param_uses_64bit ? ValueLayout.JAVA_LONG : ValueLayout.JAVA_INT;
        // C 32-bit unsigned returns always use JAVA_INT so unused upper bits of 64-bit return registers are ignored.
        u32_return_layout = ValueLayout.JAVA_INT;
        // C `unsigned long` is 64 bits on LP64, but 32 bits on Windows x64 (LLP64) and 32-bit ILP32.
        // On 32-bit `long` platforms, parameters follow u32_param_layout and returns use u32_return_layout.
        stdc_unsigned_long_param_layout = stdc_long_is_64bit ? ValueLayout.JAVA_LONG : u32_param_layout;
        stdc_unsigned_long_return_layout = stdc_long_is_64bit ? ValueLayout.JAVA_LONG : u32_return_layout;
        // Unsigned 32-bit wchar_t (e.g. Linux ARM/AArch64, 64-bit AIX) follows the u32 parameter/return rules.
        stdc_wchar_param_layout = stdc_wchar_is_32bit && !stdc_wchar_is_signed ? u32_param_layout : stdc_wchar_layout;
        stdc_wchar_return_layout = stdc_wchar_is_32bit && !stdc_wchar_is_signed ? u32_return_layout : stdc_wchar_layout;
    }

    /**
     * Determine whether a non-variadic {@code u8} (or unsigned {@code char}) parameter at {@code intArgIndex}
     * must use a 1-byte {@link ValueLayout#JAVA_BYTE} layout rather than a zero-extended {@link ValueLayout#JAVA_INT}.
     * On Darwin AArch64, register arguments (0–7) require caller zero-extension to 32 bits, whereas fixed arguments
     * spilled to the stack (&gt;= 8) must be packed at 1-byte width to match Apple's ABI.
     *
     * @param variadic {@code true} if the parameter is in the variadic region (always promoted to {@code int})
     * @param intArgIndex zero-based index among integer/pointer arguments
     * @return {@code true} if {@link ValueLayout#JAVA_BYTE} should be used for this parameter
     */
    private static boolean u8ParamUsesByte(boolean variadic, int intArgIndex) {
        return !variadic && darwin_aarch64 && intArgIndex >= 8;
    }

    /**
     * Determine the native parameter {@link MemoryLayout} for the descriptor element at {@code offs}.
     *
     * @param desc the native descriptor string
     * @param offs the index of the descriptor element
     * @param variadic {@code true} if the parameter is in the variadic region
     * @param intArgIndex zero-based index among integer/pointer arguments
     * @return the parameter memory layout (not {@code null})
     */
    private static MemoryLayout paramLayoutOf(String desc, int offs, boolean variadic, int intArgIndex) {
        // Parameter layouts may widen unsigned values on platforms with 8-byte stack slots to clear upper garbage
        // bits, while respecting sub-slot stack packing on Darwin AArch64 and sign-extension on RISC-V.
        return switch (desc.charAt(offs)) {
            case 'u' -> switch (desc.charAt(offs + 1)) {
                case 'B', 'c' -> (!variadic && intArgIndex >= 8) ? u8_stack_param_layout : ValueLayout.JAVA_INT;
                // a variadic unsigned short is promoted to int
                case 's', 'S' -> variadic ? ValueLayout.JAVA_INT : ValueLayout.JAVA_CHAR;
                case 'I', 'i' -> u32_param_layout;
                case 'J' -> ValueLayout.JAVA_LONG;
                case 'l' -> stdc_unsigned_long_param_layout;
                case '*' -> ptr_as_int_layout;
                default -> throw new IllegalArgumentException("Invalid native descriptor");
            };
            case 'e' -> u32_param_layout;
            case 's' -> switch (desc.charAt(offs + 1)) {
                // variadic arguments narrower than int are promoted to int
                case 'B', 'c' -> variadic ? ValueLayout.JAVA_INT : ValueLayout.JAVA_BYTE;
                case 'S', 's' -> variadic ? ValueLayout.JAVA_INT : ValueLayout.JAVA_SHORT;
                case 'I', 'i' -> ValueLayout.JAVA_INT;
                case 'l' -> stdc_long_layout;
                case 'J' -> ValueLayout.JAVA_LONG;
                case '*' -> ptr_as_int_layout;
                default -> throw new IllegalArgumentException("Invalid native descriptor");
            };
            case 'c' -> variadic ? ValueLayout.JAVA_INT
                    : (intArgIndex >= 8 ? stdc_char_stack_param_layout : stdc_char_layout);
            // 16-bit wchar_t (e.g. Windows) is promoted to int in variadic calls.
            case 'w' -> variadic && !stdc_wchar_is_32bit ? ValueLayout.JAVA_INT : stdc_wchar_param_layout;
            case '*' -> ValueLayout.ADDRESS;
            case 'Z' -> variadic ? ValueLayout.JAVA_INT : ValueLayout.JAVA_BOOLEAN;
            case 'F' -> variadic ? ValueLayout.JAVA_DOUBLE : ValueLayout.JAVA_FLOAT;
            case 'D' -> ValueLayout.JAVA_DOUBLE;
            default -> throw new IllegalArgumentException("Invalid native descriptor");
        };
    }

    /**
     * Determine the native return {@link MemoryLayout} for the descriptor element at {@code offs}.
     *
     * @param desc the native descriptor string
     * @param offs the index of the return descriptor element
     * @return the return memory layout (not {@code null})
     */
    private static MemoryLayout returnLayoutOf(String desc, int offs) {
        // Return layouts never assume the native callee cleared unused upper register bits: 32-bit unsigned returns
        // always use JAVA_INT (masked/widened to long in Java) and 8-bit unsigned returns mask bits 8-31 in Java.
        return switch (desc.charAt(offs)) {
            case 'u' -> switch (desc.charAt(offs + 1)) {
                case 'B', 'c' -> ValueLayout.JAVA_INT;
                case 's', 'S' -> ValueLayout.JAVA_CHAR;
                case 'I', 'i' -> u32_return_layout;
                case 'J' -> ValueLayout.JAVA_LONG;
                case 'l' -> stdc_unsigned_long_return_layout;
                case '*' -> ptr_as_int_layout;
                default -> throw new IllegalArgumentException("Invalid native descriptor");
            };
            case 'e' -> u32_return_layout;
            case 's' -> switch (desc.charAt(offs + 1)) {
                case 'B', 'c' -> ValueLayout.JAVA_BYTE;
                case 'S', 's' -> ValueLayout.JAVA_SHORT;
                case 'I', 'i' -> ValueLayout.JAVA_INT;
                case 'l' -> stdc_long_layout;
                case 'J' -> ValueLayout.JAVA_LONG;
                case '*' -> ptr_as_int_layout;
                default -> throw new IllegalArgumentException("Invalid native descriptor");
            };
            case 'c' -> stdc_char_layout;
            case 'w' -> stdc_wchar_return_layout;
            case '*' -> ValueLayout.ADDRESS;
            case 'Z' -> ValueLayout.JAVA_BOOLEAN;
            case 'F' -> ValueLayout.JAVA_FLOAT;
            case 'D' -> ValueLayout.JAVA_DOUBLE;
            default -> throw new IllegalArgumentException("Invalid native descriptor");
        };
    }

    // Replaced at build time with an actual method handle constant (so don't delete isInterface)
    private static MethodHandle staticMethod(Class<?> owner, String name, String descriptor,
            @SuppressWarnings("unused") boolean isInterface) {
        try {
            return lookup().findStatic(owner, name,
                    MethodType.fromMethodDescriptorString(descriptor, Bootstraps.class.getClassLoader()));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            throw toError(e);
        }
    }

    /**
     * Resolve the input conversion {@link MethodHandle} from Java {@code type} to the parameter layout carrier.
     *
     * @param desc the native descriptor string
     * @param offs the index of the descriptor element
     * @param type the Java parameter type
     * @param variadic {@code true} if the parameter is in the variadic region
     * @param intArgIndex zero-based index among integer/pointer arguments
     * @return the conversion method handle, or {@code null} if no conversion is needed
     */
    private static MethodHandle inputConvOf(String desc, int offs, Class<?> type, boolean variadic, int intArgIndex) {
        final char dsChar = type.descriptorString().charAt(0);
        return switch (desc.charAt(offs)) {
            case 'u' -> switch (desc.charAt(offs + 1)) {
                // downcall parameter is unsigned byte
                case 'B', 'c' -> u8ParamUsesByte(variadic, intArgIndex)
                        ? inputConvOfU8Byte(desc, offs, type, dsChar)
                        : inputConvOfU8(desc, offs, type, dsChar);
                // downcall parameter is unsigned short
                case 's', 'S' ->
                    variadic ? inputConvOfPromotedU16(desc, offs, type, dsChar) : inputConvOfU16(desc, offs, type, dsChar);
                // downcall parameter is unsigned int
                case 'I', 'i' -> inputConvOfU32(desc, offs, type, dsChar, u32_param_uses_64bit);
                // downcall parameter is unsigned C long
                case 'l' ->
                    stdc_long_is_64bit ? inputConvOfU64(desc, offs, type, dsChar)
                            : inputConvOfU32(desc, offs, type, dsChar, u32_param_uses_64bit);
                // downcall parameter is unsigned long
                case 'J' -> inputConvOfU64(desc, offs, type, dsChar);
                // downcall parameter is unsigned pointer-sized integer
                case '*' -> cpu_is_64bit ? inputConvOfU64(desc, offs, type, dsChar)
                        : inputConvOfU32(desc, offs, type, dsChar, false);
                default -> throw new IllegalArgumentException("Invalid native descriptor");
            };
            case 'e' -> inputConvOfU32(desc, offs, type, dsChar, u32_param_uses_64bit);
            case 's' -> switch (desc.charAt(offs + 1)) {
                // downcall parameter is signed byte
                case 'B', 'c' ->
                    variadic ? inputConvOfPromotedS8(desc, offs, type, dsChar) : inputConvOfS8(desc, offs, type, dsChar);
                // downcall parameter is signed short
                case 's', 'S' ->
                    variadic ? inputConvOfPromotedS16(desc, offs, type, dsChar) : inputConvOfS16(desc, offs, type, dsChar);
                // downcall parameter is signed int
                case 'i', 'I' -> inputConvOfS32(desc, offs, type, dsChar);
                // downcall parameter is signed C long
                case 'l' ->
                    stdc_long_is_64bit ? inputConvOfS64(desc, offs, type, dsChar) : inputConvOfS32(desc, offs, type, dsChar);
                // downcall parameter is signed long
                case 'J' -> inputConvOfS64(desc, offs, type, dsChar);
                // downcall parameter is signed pointer-sized integer
                case '*' -> cpu_is_64bit ? inputConvOfS64(desc, offs, type, dsChar) : inputConvOfS32(desc, offs, type, dsChar);
                default -> throw new IllegalArgumentException("Invalid native descriptor");
            };
            case 'c' -> {
                if (stdc_char_is_signed) {
                    yield variadic ? inputConvOfPromotedS8(desc, offs, type, dsChar) : inputConvOfS8(desc, offs, type, dsChar);
                } else if (u8ParamUsesByte(variadic, intArgIndex)) {
                    yield inputConvOfU8Byte(desc, offs, type, dsChar);
                } else {
                    yield inputConvOfU8(desc, offs, type, dsChar);
                }
            }
            case 'w' -> {
                if (stdc_wchar_is_32bit) {
                    yield stdc_wchar_is_signed ? inputConvOfS32(desc, offs, type, dsChar)
                            : inputConvOfU32(desc, offs, type, dsChar, u32_param_uses_64bit);
                } else if (stdc_wchar_is_signed) {
                    yield variadic ? inputConvOfPromotedS16(desc, offs, type, dsChar)
                            : inputConvOfS16(desc, offs, type, dsChar);
                } else {
                    yield variadic ? inputConvOfPromotedU16(desc, offs, type, dsChar)
                            : inputConvOfU16(desc, offs, type, dsChar);
                }
            }
            case '*' -> inputConvOfPtr(desc, offs, type);
            case 'Z' ->
                variadic ? inputConvOfPromotedBool(desc, offs, type, dsChar) : inputConvOfBool(desc, offs, type, dsChar);
            case 'F' -> variadic ? inputConvOfF64(desc, offs, type, dsChar) : inputConvOfF32(desc, offs, type, dsChar);
            case 'D' -> inputConvOfF64(desc, offs, type, dsChar);
            default -> throw new IllegalArgumentException("Invalid native descriptor");
        };
    }

    private static MethodHandle inputConvOfPtr(final String desc, final int offs, final Class<?> type) {
        return switch (type.descriptorString()) {
            case "J" -> staticMethod(MemorySegment.class, "ofAddress", "(J)Ljava/lang/foreign/MemorySegment;", true);
            case "Ljava/lang/foreign/MemorySegment;" -> null;
            case "[B" -> staticMethod(Bootstraps.class, "a2p", "([B)Ljava/lang/foreign/MemorySegment;", false);
            case "[C" -> staticMethod(Bootstraps.class, "a2p", "([C)Ljava/lang/foreign/MemorySegment;", false);
            case "[D" -> staticMethod(Bootstraps.class, "a2p", "([D)Ljava/lang/foreign/MemorySegment;", false);
            case "[F" -> staticMethod(Bootstraps.class, "a2p", "([F)Ljava/lang/foreign/MemorySegment;", false);
            case "[I" -> staticMethod(Bootstraps.class, "a2p", "([I)Ljava/lang/foreign/MemorySegment;", false);
            case "[J" -> staticMethod(Bootstraps.class, "a2p", "([J)Ljava/lang/foreign/MemorySegment;", false);
            case "[S" -> staticMethod(Bootstraps.class, "a2p", "([S)Ljava/lang/foreign/MemorySegment;", false);
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle inputConvOfBool(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> null;
            case 'B' -> staticMethod(Bootstraps.class, "b2z", "(B)Z", false);
            case 'S' -> staticMethod(Bootstraps.class, "s2z", "(S)Z", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2z", "(C)Z", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2z", "(I)Z", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2z", "(J)Z", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2z", "(D)Z", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2z", "(F)Z", false);
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    // a variadic bool is promoted to int (0 or 1)
    private static MethodHandle inputConvOfPromotedBool(final String desc, final int offs, final Class<?> type,
            final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2i", "(Z)I", false);
            case 'B' -> staticMethod(Bootstraps.class, "b2zi", "(B)I", false);
            case 'S' -> staticMethod(Bootstraps.class, "s2zi", "(S)I", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2zi", "(C)I", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2zi", "(I)I", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2zi", "(J)I", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2zi", "(D)I", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2zi", "(F)I", false);
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle inputConvOfS8(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2b", "(Z)B", false);
            case 'B' -> null;
            case 'S' -> staticMethod(Bootstraps.class, "s2b", "(S)B", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2b", "(C)B", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2b", "(I)B", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2b", "(J)B", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2b", "(D)B", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2b", "(F)B", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield staticMethod(Bootstraps.class, "n2b", "(Lio/smallrye/ffm/NativeIntValued;)B", false);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    // a variadic signed byte is promoted to int (sign-extended)
    private static MethodHandle inputConvOfPromotedS8(final String desc, final int offs, final Class<?> type,
            final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2i", "(Z)I", false);
            case 'B' -> staticMethod(Bootstraps.class, "b2i", "(B)I", false);
            case 'S' -> staticMethod(Bootstraps.class, "s2sb", "(S)I", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2sb", "(C)I", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2sb", "(I)I", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2sb", "(J)I", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2sb", "(D)I", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2sb", "(F)I", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield staticMethod(Bootstraps.class, "n2sb", "(Lio/smallrye/ffm/NativeIntValued;)I", false);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    /**
     * Resolve the input conversion for a stack-packed {@code u8} parameter whose layout is {@link ValueLayout#JAVA_BYTE}.
     * Only the low 8 bits are stored on the stack (loaded unsigned via {@code ldrb} on Darwin AArch64),
     * while floating-point values are clamped to {@code [0, 255]} before narrowing to {@code byte}.
     *
     * @param desc the native descriptor string
     * @param offs the index of the descriptor element
     * @param type the Java parameter type
     * @param dsChar the first character of {@code type}'s descriptor string
     * @return the conversion method handle, or {@code null} if {@code type} is already {@code byte}
     */
    private static MethodHandle inputConvOfU8Byte(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2b", "(Z)B", false);
            case 'B' -> null;
            case 'S' -> staticMethod(Bootstraps.class, "s2b", "(S)B", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2b", "(C)B", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2b", "(I)B", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2b", "(J)B", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2ubb", "(D)B", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2ubb", "(F)B", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield staticMethod(Bootstraps.class, "n2b", "(Lio/smallrye/ffm/NativeIntValued;)B", false);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle inputConvOfU8(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2i", "(Z)I", false);
            case 'B' -> staticMethod(Byte.class, "toUnsignedInt", "(B)I", false); // == b2ub
            case 'S' -> staticMethod(Bootstraps.class, "s2ub", "(S)I", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2ub", "(C)I", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2ub", "(I)I", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2ub", "(J)I", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2ub", "(D)I", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2ub", "(F)I", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield staticMethod(Bootstraps.class, "n2ub", "(Lio/smallrye/ffm/NativeIntValued;)I", false);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle inputConvOfS16(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2s", "(Z)S", false);
            case 'B' -> staticMethod(Bootstraps.class, "b2s", "(B)S", false);
            case 'S' -> null;
            case 'C' -> staticMethod(Bootstraps.class, "c2s", "(C)S", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2s", "(I)S", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2s", "(J)S", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2s", "(D)S", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2s", "(F)S", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield staticMethod(Bootstraps.class, "n2s", "(Lio/smallrye/ffm/NativeIntValued;)S", false);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    // a variadic signed short is promoted to int (sign-extended)
    private static MethodHandle inputConvOfPromotedS16(final String desc, final int offs, final Class<?> type,
            final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2i", "(Z)I", false);
            case 'B' -> staticMethod(Bootstraps.class, "b2i", "(B)I", false);
            case 'S' -> staticMethod(Bootstraps.class, "s2i", "(S)I", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2ss", "(C)I", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2ss", "(I)I", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2ss", "(J)I", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2ss", "(D)I", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2ss", "(F)I", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield staticMethod(Bootstraps.class, "n2ss", "(Lio/smallrye/ffm/NativeIntValued;)I", false);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle inputConvOfU16(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2c", "(Z)C", false);
            case 'S' -> staticMethod(Bootstraps.class, "s2c", "(S)C", false);
            case 'C' -> null;
            case 'I' -> staticMethod(Bootstraps.class, "i2c", "(I)C", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2c", "(J)C", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2c", "(D)C", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2c", "(F)C", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield staticMethod(Bootstraps.class, "n2c", "(Lio/smallrye/ffm/NativeIntValued;)C", false);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    // a variadic unsigned short is promoted to int (zero-extended)
    private static MethodHandle inputConvOfPromotedU16(final String desc, final int offs, final Class<?> type,
            final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2i", "(Z)I", false);
            case 'S' -> staticMethod(Short.class, "toUnsignedInt", "(S)I", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2i", "(C)I", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2us", "(I)I", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2us", "(J)I", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2us", "(D)I", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2us", "(F)I", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield staticMethod(Bootstraps.class, "n2us", "(Lio/smallrye/ffm/NativeIntValued;)I", false);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle inputConvOfS32(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2i", "(Z)I", false);
            case 'B' -> staticMethod(Bootstraps.class, "b2i", "(B)I", false);
            case 'S' -> staticMethod(Bootstraps.class, "s2i", "(S)I", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2i", "(C)I", false);
            case 'I' -> null;
            case 'J' -> staticMethod(Bootstraps.class, "l2i", "(J)I", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2i", "(D)I", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2i", "(F)I", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield staticMethod(Bootstraps.class, "n2i", "(Lio/smallrye/ffm/NativeIntValued;)I", false);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    /**
     * Resolve the input conversion for a 32-bit unsigned integer parameter.
     *
     * @param desc the native descriptor string
     * @param offs the index of the descriptor element
     * @param type the Java parameter type
     * @param dsChar the first character of {@code type}'s descriptor string
     * @param wide {@code true} if the native parameter layout is {@link ValueLayout#JAVA_LONG} (zero-extended),
     *        {@code false} if it is {@link ValueLayout#JAVA_INT}
     * @return the conversion method handle, or {@code null} if no conversion is needed
     */
    private static MethodHandle inputConvOfU32(final String desc, final int offs, final Class<?> type, final char dsChar,
            final boolean wide) {
        if (wide) {
            return switch (dsChar) {
                case 'Z' -> staticMethod(Bootstraps.class, "z2l", "(Z)J", false);
                case 'B' -> staticMethod(Byte.class, "toUnsignedLong", "(B)J", false);
                case 'C' -> staticMethod(Bootstraps.class, "c2l", "(C)J", false);
                case 'S' -> staticMethod(Short.class, "toUnsignedLong", "(S)J", false);
                case 'I' -> staticMethod(Integer.class, "toUnsignedLong", "(I)J", false);
                case 'J' -> staticMethod(Bootstraps.class, "l2uil", "(J)J", false);
                case 'D' -> staticMethod(Bootstraps.class, "d2uil", "(D)J", false);
                case 'F' -> staticMethod(Bootstraps.class, "f2uil", "(F)J", false);
                case 'L' -> {
                    if (NativeIntValued.class.isAssignableFrom(type)) {
                        yield staticMethod(Bootstraps.class, "n2uil", "(Lio/smallrye/ffm/NativeIntValued;)J", false);
                    } else {
                        throw invalidTypeForDescType(desc, offs, type);
                    }
                }
                default -> throw invalidTypeForDescType(desc, offs, type);
            };
        } else {
            return switch (dsChar) {
                case 'Z' -> staticMethod(Bootstraps.class, "z2i", "(Z)I", false);
                case 'B' -> staticMethod(Byte.class, "toUnsignedInt", "(B)I", false);
                case 'S' -> staticMethod(Short.class, "toUnsignedInt", "(S)I", false);
                case 'C' -> staticMethod(Bootstraps.class, "c2i", "(C)I", false);
                case 'I' -> null;
                case 'D' -> staticMethod(Bootstraps.class, "d2ui", "(D)I", false);
                case 'F' -> staticMethod(Bootstraps.class, "f2ui", "(F)I", false);
                case 'J' -> staticMethod(Bootstraps.class, "l2i", "(J)I", false);
                case 'L' -> {
                    if (NativeIntValued.class.isAssignableFrom(type)) {
                        yield staticMethod(Bootstraps.class, "n2i", "(Lio/smallrye/ffm/NativeIntValued;)I", false);
                    } else {
                        throw invalidTypeForDescType(desc, offs, type);
                    }
                }
                default -> throw invalidTypeForDescType(desc, offs, type);
            };
        }
    }

    private static MethodHandle inputConvOfS64(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2l", "(Z)J", false);
            case 'B' -> staticMethod(Bootstraps.class, "b2l", "(B)J", false);
            case 'S' -> staticMethod(Bootstraps.class, "s2l", "(S)J", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2l", "(C)J", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2l", "(I)J", false);
            case 'J' -> null;
            case 'D' -> staticMethod(Bootstraps.class, "d2l", "(D)J", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2l", "(F)J", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield staticMethod(Bootstraps.class, "n2l", "(Lio/smallrye/ffm/NativeIntValued;)J", false);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle inputConvOfU64(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2l", "(Z)J", false);
            case 'B' -> staticMethod(Bootstraps.class, "b2l", "(B)J", false);
            case 'S' -> staticMethod(Short.class, "toUnsignedLong", "(S)J", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2l", "(C)J", false);
            case 'I' -> staticMethod(Integer.class, "toUnsignedLong", "(I)J", false);
            case 'J' -> null;
            case 'D' -> staticMethod(Bootstraps.class, "d2ul", "(D)J", false);
            case 'F' -> staticMethod(Bootstraps.class, "f2ul", "(F)J", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield staticMethod(Bootstraps.class, "n2uil", "(Lio/smallrye/ffm/NativeIntValued;)J", false);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle inputConvOfF32(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2f", "(Z)F", false);
            case 'B' -> staticMethod(Bootstraps.class, "b2f", "(B)F", false);
            case 'S' -> staticMethod(Bootstraps.class, "s2f", "(S)F", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2f", "(C)F", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2f", "(I)F", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2f", "(J)F", false);
            case 'D' -> staticMethod(Bootstraps.class, "d2f", "(D)F", false);
            case 'F' -> null;
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle inputConvOfF64(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "z2d", "(Z)D", false);
            case 'B' -> staticMethod(Bootstraps.class, "b2d", "(B)D", false);
            case 'S' -> staticMethod(Bootstraps.class, "s2d", "(S)D", false);
            case 'C' -> staticMethod(Bootstraps.class, "c2d", "(C)D", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2d", "(I)D", false);
            case 'J' -> staticMethod(Bootstraps.class, "l2d", "(J)D", false);
            case 'D' -> null;
            case 'F' -> staticMethod(Bootstraps.class, "f2d", "(F)D", false);
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle ofNativeValueHandle(final MethodHandles.Lookup lookup, final Class<?> type) {
        try {
            return lookup.findStatic(type, "ofNativeValue", MethodType.methodType(type, int.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            throw toError(e);
        }
    }

    private static MethodHandle outputConvOf(final MethodHandles.Lookup lookup, String desc, int offs, Class<?> type) {
        final char dsChar = type.descriptorString().charAt(0);
        return switch (desc.charAt(offs)) {
            case 'u' -> switch (desc.charAt(offs + 1)) {
                // downcall return is unsigned byte
                case 'B', 'c' -> outputConvOfU8(lookup, desc, offs, type, dsChar);
                // downcall return is unsigned short
                case 's', 'S' -> outputConvOfU16(lookup, desc, offs, type, dsChar);
                // downcall return is unsigned int (always JAVA_INT so upper 32 register bits are ignored)
                case 'I', 'i' -> outputConvOfU32(lookup, desc, offs, type, dsChar);
                // downcall return is unsigned C long
                case 'l' ->
                    stdc_long_is_64bit ? outputConvOfU64(lookup, desc, offs, type, dsChar)
                            : outputConvOfU32(lookup, desc, offs, type, dsChar);
                // downcall return is unsigned long
                case 'J' -> outputConvOfU64(lookup, desc, offs, type, dsChar);
                // downcall return is unsigned pointer-sized integer
                case '*' ->
                    cpu_is_64bit ? outputConvOfU64(lookup, desc, offs, type, dsChar)
                            : outputConvOfU32(lookup, desc, offs, type, dsChar);
                default -> throw new IllegalArgumentException("Invalid native descriptor");
            };
            case 'e' -> outputConvOfU32(lookup, desc, offs, type, dsChar);
            case 's' -> switch (desc.charAt(offs + 1)) {
                // downcall parameter is signed byte
                case 'B', 'c' -> outputConvOfS8(lookup, desc, offs, type, dsChar);
                // downcall parameter is signed short
                case 's', 'S' -> outputConvOfS16(lookup, desc, offs, type, dsChar);
                // downcall parameter is signed int
                case 'i', 'I' -> outputConvOfS32(lookup, desc, offs, type, dsChar);
                // downcall parameter is signed C long
                case 'l' ->
                    stdc_long_is_64bit ? outputConvOfS64(lookup, desc, offs, type, dsChar)
                            : outputConvOfS32(lookup, desc, offs, type, dsChar);
                // downcall parameter is signed long
                case 'J' -> outputConvOfS64(lookup, desc, offs, type, dsChar);
                // downcall parameter is signed pointer-sized integer
                case '*' ->
                    cpu_is_64bit ? outputConvOfS64(lookup, desc, offs, type, dsChar)
                            : outputConvOfS32(lookup, desc, offs, type, dsChar);
                default -> throw new IllegalArgumentException("Invalid native descriptor");
            };
            case 'c' ->
                stdc_char_is_signed ? outputConvOfS8(lookup, desc, offs, type, dsChar)
                        : outputConvOfU8(lookup, desc, offs, type, dsChar);
            case 'w' -> stdc_wchar_is_signed
                    ? stdc_wchar_is_32bit ? outputConvOfS32(lookup, desc, offs, type, dsChar)
                            : outputConvOfS16(lookup, desc, offs, type, dsChar)
                    : stdc_wchar_is_32bit ? outputConvOfU32(lookup, desc, offs, type, dsChar)
                            : outputConvOfU16(lookup, desc, offs, type, dsChar);
            case '*' -> outputConvOfPtr(desc, offs, type);
            case 'Z' -> outputConvOfBool(desc, offs, type, dsChar);
            case 'F' -> outputConvOfF32(desc, offs, type, dsChar);
            case 'D' -> outputConvOfF64(desc, offs, type, dsChar);
            default -> throw new IllegalArgumentException("Invalid native descriptor");
        };
    }

    private static MethodHandle outputConvOfPtr(final String desc, final int offs, final Class<?> type) {
        return switch (type.descriptorString()) {
            case "Z" -> staticMethod(Bootstraps.class, "p2z", "(Ljava/lang/foreign/MemorySegment;)Z", false);
            case "I" -> staticMethod(Bootstraps.class, "p2i", "(Ljava/lang/foreign/MemorySegment;)I", false);
            case "J" -> staticMethod(Bootstraps.class, "p2l", "(Ljava/lang/foreign/MemorySegment;)J", false);
            case "Ljava/lang/foreign/MemorySegment;" -> null;
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle outputConvOfBool(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> null;
            case 'B' -> staticMethod(Bootstraps.class, "z2b", "(Z)B", false);
            case 'S' -> staticMethod(Bootstraps.class, "z2s", "(Z)S", false);
            case 'C' -> staticMethod(Bootstraps.class, "z2c", "(Z)C", false);
            case 'I' -> staticMethod(Bootstraps.class, "z2i", "(Z)I", false);
            case 'J' -> staticMethod(Bootstraps.class, "z2l", "(Z)J", false);
            case 'D' -> staticMethod(Bootstraps.class, "z2d", "(Z)D", false);
            case 'F' -> staticMethod(Bootstraps.class, "z2f", "(Z)F", false);
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle outputConvOfS8(final MethodHandles.Lookup lookup, final String desc, final int offs,
            final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "b2z", "(B)Z", false);
            case 'B' -> null;
            case 'S' -> staticMethod(Bootstraps.class, "b2s", "(B)S", false);
            case 'I' -> staticMethod(Bootstraps.class, "b2i", "(B)I", false);
            case 'J' -> staticMethod(Bootstraps.class, "b2l", "(B)J", false);
            case 'D' -> staticMethod(Bootstraps.class, "b2d", "(B)D", false);
            case 'F' -> staticMethod(Bootstraps.class, "b2f", "(B)F", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield MethodHandles.filterReturnValue(
                            staticMethod(Bootstraps.class, "b2i", "(B)I", false),
                            ofNativeValueHandle(lookup, type));
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    // the layout is int (see layoutOf); bits 8-31 are not guaranteed to be zero, so each conversion clears them
    private static MethodHandle outputConvOfU8(final MethodHandles.Lookup lookup, final String desc, final int offs,
            final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "ub2z", "(I)Z", false);
            case 'B' -> staticMethod(Bootstraps.class, "i2b", "(I)B", false);
            case 'S' -> staticMethod(Bootstraps.class, "ub2s", "(I)S", false);
            case 'C' -> staticMethod(Bootstraps.class, "ub2c", "(I)C", false);
            case 'I' -> staticMethod(Bootstraps.class, "i2ub", "(I)I", false);
            case 'J' -> staticMethod(Bootstraps.class, "ub2l", "(I)J", false);
            case 'D' -> staticMethod(Bootstraps.class, "ub2d", "(I)D", false);
            case 'F' -> staticMethod(Bootstraps.class, "ub2f", "(I)F", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield MethodHandles.filterReturnValue(
                            staticMethod(Bootstraps.class, "i2ub", "(I)I", false),
                            ofNativeValueHandle(lookup, type));
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle outputConvOfS16(final MethodHandles.Lookup lookup, final String desc, final int offs,
            final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "s2z", "(S)Z", false);
            case 'B' -> staticMethod(Bootstraps.class, "s2b", "(S)B", false);
            case 'C' -> staticMethod(Bootstraps.class, "s2c", "(S)C", false);
            case 'S' -> null;
            case 'I' -> staticMethod(Bootstraps.class, "s2i", "(S)I", false);
            case 'J' -> staticMethod(Bootstraps.class, "s2l", "(S)J", false);
            case 'D' -> staticMethod(Bootstraps.class, "s2d", "(S)D", false);
            case 'F' -> staticMethod(Bootstraps.class, "s2f", "(S)F", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield MethodHandles.filterReturnValue(
                            staticMethod(Bootstraps.class, "s2i", "(S)I", false),
                            ofNativeValueHandle(lookup, type));
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle outputConvOfU16(final MethodHandles.Lookup lookup, final String desc, final int offs,
            final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "c2z", "(C)Z", false);
            case 'B' -> staticMethod(Bootstraps.class, "c2b", "(C)B", false);
            case 'S' -> staticMethod(Bootstraps.class, "c2s", "(C)S", false);
            case 'C' -> null;
            case 'I' -> staticMethod(Bootstraps.class, "c2i", "(C)I", false);
            case 'J' -> staticMethod(Bootstraps.class, "c2l", "(C)J", false);
            case 'D' -> staticMethod(Bootstraps.class, "c2d", "(C)D", false);
            case 'F' -> staticMethod(Bootstraps.class, "c2f", "(C)F", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield MethodHandles.filterReturnValue(
                            staticMethod(Bootstraps.class, "c2i", "(C)I", false),
                            ofNativeValueHandle(lookup, type));
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle outputConvOfS32(final MethodHandles.Lookup lookup, final String desc, final int offs,
            final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "i2z", "(I)Z", false);
            case 'B' -> staticMethod(Bootstraps.class, "i2b", "(I)B", false);
            case 'S' -> staticMethod(Bootstraps.class, "i2s", "(I)S", false);
            case 'C' -> staticMethod(Bootstraps.class, "i2c", "(I)C", false);
            case 'I' -> null;
            case 'J' -> staticMethod(Bootstraps.class, "i2l", "(I)J", false);
            case 'D' -> staticMethod(Bootstraps.class, "i2d", "(I)D", false);
            case 'F' -> staticMethod(Bootstraps.class, "i2f", "(I)F", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield ofNativeValueHandle(lookup, type);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    /**
     * Resolve the output conversion for a 32-bit unsigned integer return value.
     *
     * @param lookup the caller lookup
     * @param desc the native descriptor string
     * @param offs the index of the return descriptor element
     * @param type the Java return type
     * @param dsChar the first character of {@code type}'s descriptor string
     * @return the conversion method handle, or {@code null} if no conversion is needed
     */
    private static MethodHandle outputConvOfU32(final MethodHandles.Lookup lookup, final String desc, final int offs,
            final Class<?> type, final char dsChar) {
        // Return layout is JAVA_INT (only low 32 bits of the return register are guaranteed valid by C ABIs),
        // so widening to long/float/double zero-extends in Java rather than trusting upper register bits.
        return switch (dsChar) {
            case 'J' -> staticMethod(Integer.class, "toUnsignedLong", "(I)J", false);
            case 'D' -> staticMethod(Bootstraps.class, "ui2d", "(I)D", false);
            case 'F' -> staticMethod(Bootstraps.class, "ui2f", "(I)F", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield ofNativeValueHandle(lookup, type);
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> outputConvOfS32(lookup, desc, offs, type, dsChar);
        };
    }

    private static MethodHandle outputConvOfS64(final MethodHandles.Lookup lookup, final String desc, final int offs,
            final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "l2z", "(J)Z", false);
            case 'B' -> staticMethod(Bootstraps.class, "l2b", "(J)B", false);
            case 'S' -> staticMethod(Bootstraps.class, "l2s", "(J)S", false);
            case 'C' -> staticMethod(Bootstraps.class, "l2c", "(J)C", false);
            case 'I' -> staticMethod(Bootstraps.class, "l2i", "(J)I", false);
            case 'J' -> null;
            case 'D' -> staticMethod(Bootstraps.class, "l2d", "(J)D", false);
            case 'F' -> staticMethod(Bootstraps.class, "l2f", "(J)F", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield MethodHandles.filterReturnValue(
                            staticMethod(Bootstraps.class, "l2i", "(J)I", false),
                            ofNativeValueHandle(lookup, type));
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle outputConvOfU64(final MethodHandles.Lookup lookup, final String desc, final int offs,
            final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'D' -> staticMethod(Bootstraps.class, "ul2d", "(J)D", false);
            case 'F' -> staticMethod(Bootstraps.class, "ul2f", "(J)F", false);
            default -> outputConvOfS64(lookup, desc, offs, type, dsChar);
        };
    }

    private static MethodHandle outputConvOfF32(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'B' -> staticMethod(Bootstraps.class, "f2b", "(F)B", false);
            case 'S' -> staticMethod(Bootstraps.class, "f2s", "(F)S", false);
            case 'C' -> staticMethod(Bootstraps.class, "f2c", "(F)C", false);
            case 'I' -> staticMethod(Bootstraps.class, "f2i", "(F)I", false);
            case 'Z' -> staticMethod(Bootstraps.class, "f2z", "(F)Z", false);
            case 'J' -> staticMethod(Bootstraps.class, "f2l", "(F)J", false);
            case 'D' -> staticMethod(Bootstraps.class, "f2d", "(F)D", false);
            case 'F' -> null;
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static MethodHandle outputConvOfF64(final String desc, final int offs, final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'B' -> staticMethod(Bootstraps.class, "d2b", "(D)B", false);
            case 'S' -> staticMethod(Bootstraps.class, "d2s", "(D)S", false);
            case 'C' -> staticMethod(Bootstraps.class, "d2c", "(D)C", false);
            case 'I' -> staticMethod(Bootstraps.class, "d2i", "(D)I", false);
            case 'Z' -> staticMethod(Bootstraps.class, "d2z", "(D)Z", false);
            case 'J' -> staticMethod(Bootstraps.class, "d2l", "(D)J", false);
            case 'D' -> null;
            case 'F' -> staticMethod(Bootstraps.class, "d2f", "(D)F", false);
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    // converters (referenced by method handle)

    // native int value enum to...

    @SuppressWarnings("unused")
    private static byte n2b(NativeIntValued val) {
        return (byte) val.nativeValue();
    }

    @SuppressWarnings("unused")
    private static int n2ub(NativeIntValued val) {
        return val.nativeValue() & 0xff;
    }

    @SuppressWarnings("unused")
    private static int n2sb(NativeIntValued val) {
        return (byte) val.nativeValue();
    }

    @SuppressWarnings("unused")
    private static short n2s(NativeIntValued val) {
        return (short) val.nativeValue();
    }

    @SuppressWarnings("unused")
    private static char n2c(NativeIntValued val) {
        return (char) val.nativeValue();
    }

    @SuppressWarnings("unused")
    private static int n2ss(NativeIntValued val) {
        return (short) val.nativeValue();
    }

    @SuppressWarnings("unused")
    private static int n2us(NativeIntValued val) {
        return (char) val.nativeValue();
    }

    @SuppressWarnings("unused")
    private static int n2i(NativeIntValued val) {
        return val.nativeValue();
    }

    @SuppressWarnings("unused")
    private static long n2uil(NativeIntValued val) {
        return val.nativeValue() & 0xffff_ffffL;
    }

    @SuppressWarnings("unused")
    private static long n2l(NativeIntValued val) {
        return val.nativeValue();
    }

    // array to pointer (null-safe)

    @SuppressWarnings("unused")
    private static MemorySegment a2p(byte[] val) {
        return val == null ? MemorySegment.NULL : MemorySegment.ofArray(val);
    }

    @SuppressWarnings("unused")
    private static MemorySegment a2p(char[] val) {
        return val == null ? MemorySegment.NULL : MemorySegment.ofArray(val);
    }

    @SuppressWarnings("unused")
    private static MemorySegment a2p(double[] val) {
        return val == null ? MemorySegment.NULL : MemorySegment.ofArray(val);
    }

    @SuppressWarnings("unused")
    private static MemorySegment a2p(float[] val) {
        return val == null ? MemorySegment.NULL : MemorySegment.ofArray(val);
    }

    @SuppressWarnings("unused")
    private static MemorySegment a2p(int[] val) {
        return val == null ? MemorySegment.NULL : MemorySegment.ofArray(val);
    }

    @SuppressWarnings("unused")
    private static MemorySegment a2p(long[] val) {
        return val == null ? MemorySegment.NULL : MemorySegment.ofArray(val);
    }

    @SuppressWarnings("unused")
    private static MemorySegment a2p(short[] val) {
        return val == null ? MemorySegment.NULL : MemorySegment.ofArray(val);
    }

    // pointer to...

    @SuppressWarnings("unused")
    private static boolean p2z(MemorySegment val) {
        return val != null && val.address() != 0;
    }

    @SuppressWarnings("unused")
    private static int p2i(MemorySegment val) {
        if (cpu_is_64bit) {
            throw new IllegalArgumentException("Pointer cannot be passed as 32-bit integer on 64-bit platforms");
        }
        if (val.isNative()) {
            return (int) val.address();
        }
        throw new IllegalArgumentException("Heap pointer cannot be passed as integer");
    }

    @SuppressWarnings("unused")
    private static long p2l(MemorySegment val) {
        if (val.isNative()) {
            return val.address();
        }
        throw new IllegalArgumentException("Heap pointer cannot be passed as integer");
    }

    // boolean to...

    @SuppressWarnings("unused")
    private static byte z2b(boolean val) {
        return (byte) z2i(val);
    }

    @SuppressWarnings("unused")
    private static char z2c(boolean val) {
        return (char) z2i(val);
    }

    @SuppressWarnings("unused")
    private static short z2s(boolean val) {
        return (short) z2i(val);
    }

    @SuppressWarnings("unused")
    private static int z2i(boolean val) {
        return val ? 1 : 0;
    }

    @SuppressWarnings("unused")
    private static long z2l(boolean val) {
        return z2i(val);
    }

    @SuppressWarnings("unused")
    private static float z2f(boolean val) {
        return z2i(val);
    }

    @SuppressWarnings("unused")
    private static double z2d(boolean val) {
        return z2i(val);
    }

    // byte to...

    @SuppressWarnings("unused")
    private static short b2s(byte val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static int b2i(byte val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static long b2l(byte val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static float b2f(byte val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static double b2d(byte val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static int b2ub(byte val) {
        return val & 0xff;
    }

    @SuppressWarnings("unused")
    private static long b2ubl(byte val) {
        return val & 0xffL;
    }

    @SuppressWarnings("unused")
    private static short b2ubs(byte val) {
        return (short) (val & 0xff);
    }

    @SuppressWarnings("unused")
    private static char b2ubc(byte val) {
        return (char) (val & 0xff);
    }

    @SuppressWarnings("unused")
    private static float b2ubf(byte val) {
        return val & 0xff;
    }

    @SuppressWarnings("unused")
    private static double b2ubd(byte val) {
        return val & 0xff;
    }

    @SuppressWarnings("unused")
    private static String p2str(MemorySegment val) {
        return val == null || val.address() == 0L ? null : val.reinterpret(Long.MAX_VALUE).getString(0L);
    }

    @SuppressWarnings("unused")
    private static MemorySegment str2p(String val) {
        return val == null ? MemorySegment.NULL : Arena.ofAuto().allocateFrom(val);
    }

    @SuppressWarnings("unused")
    private static boolean b2z(byte val) {
        return val != 0;
    }

    @SuppressWarnings("unused")
    private static int b2zi(byte val) {
        return z2i(b2z(val));
    }

    // short to...

    @SuppressWarnings("unused")
    private static int s2ub(short val) {
        return val & 0xff;
    }

    @SuppressWarnings("unused")
    private static char s2c(short val) {
        return (char) val;
    }

    @SuppressWarnings("unused")
    private static int s2i(short val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static long s2l(short val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static float s2f(short val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static double s2d(short val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static byte s2b(short val) {
        return (byte) val;
    }

    @SuppressWarnings("unused")
    private static boolean s2z(short val) {
        return val != 0;
    }

    @SuppressWarnings("unused")
    private static int s2sb(short val) {
        return (byte) val;
    }

    @SuppressWarnings("unused")
    private static int s2zi(short val) {
        return z2i(s2z(val));
    }

    // char to...

    @SuppressWarnings("unused")
    private static byte c2b(char val) {
        return (byte) val;
    }

    @SuppressWarnings("unused")
    private static int c2ub(char val) {
        return val & 0xff;
    }

    @SuppressWarnings("unused")
    private static short c2s(char val) {
        return (short) val;
    }

    @SuppressWarnings("unused")
    private static int c2i(char val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static long c2l(char val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static float c2f(char val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static double c2d(char val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static boolean c2z(char val) {
        return val != 0;
    }

    @SuppressWarnings("unused")
    private static int c2sb(char val) {
        return (byte) val;
    }

    @SuppressWarnings("unused")
    private static int c2ss(char val) {
        return (short) val;
    }

    @SuppressWarnings("unused")
    private static int c2zi(char val) {
        return z2i(c2z(val));
    }

    // int to...

    @SuppressWarnings("unused")
    private static byte i2b(int val) {
        return (byte) val;
    }

    @SuppressWarnings("unused")
    private static int i2ub(int val) {
        return val & 0xff;
    }

    @SuppressWarnings("unused")
    private static short i2s(int val) {
        return (short) val;
    }

    @SuppressWarnings("unused")
    private static char i2c(int val) {
        return (char) val;
    }

    @SuppressWarnings("unused")
    private static long i2l(int val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static float i2f(int val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static double i2d(int val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static boolean i2z(int val) {
        return val != 0;
    }

    @SuppressWarnings("unused")
    private static int i2sb(int val) {
        return (byte) val;
    }

    @SuppressWarnings("unused")
    private static int i2ss(int val) {
        return (short) val;
    }

    @SuppressWarnings("unused")
    private static int i2us(int val) {
        return (char) val;
    }

    @SuppressWarnings("unused")
    private static int i2zi(int val) {
        return z2i(i2z(val));
    }

    // long to...

    @SuppressWarnings("unused")
    private static byte l2b(long val) {
        return (byte) val;
    }

    @SuppressWarnings("unused")
    private static int l2ub(long val) {
        return (int) (val & 0xff);
    }

    @SuppressWarnings("unused")
    private static short l2s(long val) {
        return (short) val;
    }

    @SuppressWarnings("unused")
    private static char l2c(long val) {
        return (char) val;
    }

    @SuppressWarnings("unused")
    private static int l2i(long val) {
        return (int) val;
    }

    @SuppressWarnings("unused")
    private static long l2uil(long val) {
        return Integer.toUnsignedLong((int) val);
    }

    @SuppressWarnings("unused")
    private static float l2f(long val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static double l2d(long val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static boolean l2z(long val) {
        return val != 0;
    }

    @SuppressWarnings("unused")
    private static int l2sb(long val) {
        return (byte) val;
    }

    @SuppressWarnings("unused")
    private static int l2ss(long val) {
        return (short) val;
    }

    @SuppressWarnings("unused")
    private static int l2us(long val) {
        return (char) val;
    }

    @SuppressWarnings("unused")
    private static int l2zi(long val) {
        return z2i(l2z(val));
    }

    // unsigned int to...

    @SuppressWarnings("unused")
    private static float ui2f(int val) {
        return Integer.toUnsignedLong(val);
    }

    @SuppressWarnings("unused")
    private static double ui2d(int val) {
        return Integer.toUnsignedLong(val);
    }

    // unsigned long to...

    @SuppressWarnings("unused")
    private static float ul2f(long val) {
        if (val >= 0) {
            return val;
        }
        // halve (keeping the low bit so rounding stays correct), convert, and double
        return (float) ((val >>> 1) | (val & 1)) * 2.0f;
    }

    @SuppressWarnings("unused")
    private static double ul2d(long val) {
        if (val >= 0) {
            return val;
        }
        // halve (keeping the low bit so rounding stays correct), convert, and double
        return (double) ((val >>> 1) | (val & 1)) * 2.0;
    }

    // unsigned byte (in an int) to...

    @SuppressWarnings("unused")
    private static boolean ub2z(int val) {
        return (val & 0xff) != 0;
    }

    @SuppressWarnings("unused")
    private static short ub2s(int val) {
        return (short) (val & 0xff);
    }

    @SuppressWarnings("unused")
    private static char ub2c(int val) {
        return (char) (val & 0xff);
    }

    @SuppressWarnings("unused")
    private static long ub2l(int val) {
        return val & 0xff;
    }

    @SuppressWarnings("unused")
    private static float ub2f(int val) {
        return val & 0xff;
    }

    @SuppressWarnings("unused")
    private static double ub2d(int val) {
        return val & 0xff;
    }

    // float to...

    @SuppressWarnings("unused")
    private static byte f2b(float val) {
        return (byte) Math.min(Math.max((int) val, Byte.MIN_VALUE), Byte.MAX_VALUE);
    }

    @SuppressWarnings("unused")
    private static int f2ub(float val) {
        return Math.min(Math.max((int) val, 0), 0xff);
    }

    @SuppressWarnings("unused")
    private static byte f2ubb(float val) {
        return (byte) f2ub(val);
    }

    @SuppressWarnings("unused")
    private static short f2s(float val) {
        return (short) Math.min(Math.max((int) val, Short.MIN_VALUE), Short.MAX_VALUE);
    }

    @SuppressWarnings("unused")
    private static char f2c(float val) {
        return (char) Math.min(Math.max((int) val, Character.MIN_VALUE), Character.MAX_VALUE);
    }

    @SuppressWarnings("unused")
    private static int f2i(float val) {
        return (int) val;
    }

    @SuppressWarnings("unused")
    private static long f2uil(float val) {
        return Math.min(Math.max((long) val, 0), 0xffff_ffffL);
    }

    @SuppressWarnings("unused")
    private static int f2ui(float val) {
        return (int) f2uil(val);
    }

    @SuppressWarnings("unused")
    private static long f2l(float val) {
        return (long) val;
    }

    @SuppressWarnings("unused")
    private static long f2ul(float val) {
        return d2ul(val);
    }

    @SuppressWarnings("unused")
    private static double f2d(float val) {
        return val;
    }

    @SuppressWarnings("unused")
    private static boolean f2z(float val) {
        return val != 0;
    }

    @SuppressWarnings("unused")
    private static int f2sb(float val) {
        return f2b(val);
    }

    @SuppressWarnings("unused")
    private static int f2ss(float val) {
        return f2s(val);
    }

    @SuppressWarnings("unused")
    private static int f2us(float val) {
        return f2c(val);
    }

    @SuppressWarnings("unused")
    private static int f2zi(float val) {
        return z2i(f2z(val));
    }

    // double to...

    @SuppressWarnings("unused")
    private static byte d2b(double val) {
        return (byte) Math.min(Math.max((int) val, Byte.MIN_VALUE), Byte.MAX_VALUE);
    }

    @SuppressWarnings("unused")
    private static int d2ub(double val) {
        return Math.min(Math.max((int) val, 0), 0xff);
    }

    @SuppressWarnings("unused")
    private static byte d2ubb(double val) {
        return (byte) d2ub(val);
    }

    @SuppressWarnings("unused")
    private static short d2s(double val) {
        return (short) Math.min(Math.max((int) val, Short.MIN_VALUE), Short.MAX_VALUE);
    }

    @SuppressWarnings("unused")
    private static char d2c(double val) {
        return (char) Math.min(Math.max((int) val, Character.MIN_VALUE), Character.MAX_VALUE);
    }

    @SuppressWarnings("unused")
    private static int d2i(double val) {
        return (int) val;
    }

    @SuppressWarnings("unused")
    private static long d2uil(double val) {
        return Math.min(Math.max((long) val, 0), 0xffff_ffffL);
    }

    @SuppressWarnings("unused")
    private static int d2ui(double val) {
        return (int) d2uil(val);
    }

    @SuppressWarnings("unused")
    private static long d2l(double val) {
        return (long) val;
    }

    @SuppressWarnings("unused")
    private static long d2ul(double val) {
        if (Double.isNaN(val) || val < 0) {
            return 0;
        }
        if (val > Math.pow(2, 64) - 1) {
            return 0xffff_ffff_ffff_ffffL;
        }
        if (val <= Long.MAX_VALUE) {
            return (long) val;
        }
        long lv = Long.MAX_VALUE + (long) (val - (double) Long.MAX_VALUE) + 1;
        if (lv >= 0) {
            return Long.MIN_VALUE;
        }
        return lv;
    }

    @SuppressWarnings("unused")
    private static float d2f(double val) {
        return (float) val;
    }

    @SuppressWarnings("unused")
    private static boolean d2z(double val) {
        return val != 0;
    }

    @SuppressWarnings("unused")
    private static int d2sb(double val) {
        return d2b(val);
    }

    @SuppressWarnings("unused")
    private static int d2ss(double val) {
        return d2s(val);
    }

    @SuppressWarnings("unused")
    private static int d2us(double val) {
        return d2c(val);
    }

    @SuppressWarnings("unused")
    private static int d2zi(double val) {
        return z2i(d2z(val));
    }

    private static final boolean fillErrno;
    private static final MemorySegment errnoSym;
    private static final Linker.Option[] CRITICAL_FALSE_OPTIONS = { Linker.Option.critical(false) };

    static {
        fillErrno = switch (Runtime.version().feature()) {
            case 25, 26 -> true;
            default -> false;
        };
        if (fillErrno) {
            // ref: https://bugs.openjdk.org/browse/JDK-8378559
            errnoSym = Linker.nativeLinker().defaultLookup().findOrThrow(switch (OS.current()) {
                case WINDOWS, Z -> "_errno";
                case LINUX -> "__errno_location";
                case MAC -> "__error";
                case AIX -> "_Errno";
                case SOLARIS -> "___errno";
                default -> throw new UnsupportedOperationException("Cannot resolve errno function on current OS");
            });
        } else {
            errnoSym = null;
        }
    }

    private static final VarHandle errnoGroupHandle = callStateHandle(lookup(), "errno", VarHandle.class);

    @SuppressWarnings("unused")
    private static MemorySegment fillErrno(MemorySegment capture, MethodHandle errnoPtr) throws Throwable {
        ((MemorySegment) errnoPtr.invokeExact()).set(ValueLayout.JAVA_INT, 0,
                (int) errnoGroupHandle.get(capture, 0L));
        return capture;
    }

    private static IllegalArgumentException invalidTypeForDescType(final String desc, final int offs, final Class<?> type) {
        return new IllegalArgumentException(
                "Invalid type " + type + " for native descriptor type " + desc.substring(offs, offs + charCount(desc, offs)));
    }

    private static WrongMethodTypeException wrongType(final MethodType type, final MethodType downcallType) {
        return new WrongMethodTypeException(
                "Incompatible types (expected " + type + " but downcall type is " + downcallType + ")");
    }

    /**
     * Invoke-dynamic bootstrap for reading a scalar or pointer member of a {@link Struct @Struct} or {@link Union @Union}.
     * The call site signature must be {@code (MemorySegment) -> FieldType}.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param fieldName the structure or union member name (must not be {@code null})
     * @param type the call site method type {@code (MemorySegment) -> T} (must not be {@code null})
     * @param layout the resolved group layout, or {@code null} if unsupported on this platform
     * @param asTypeName the {@link AsType} name for the member on this platform (must not be {@code null})
     * @return a call site which reads and converts the member value (not {@code null})
     */
    public static CallSite structGet(MethodHandles.Lookup lookup, String fieldName, MethodType type,
            MemoryLayout layout, String asTypeName) {
        if (type.parameterCount() != 1 || type.parameterType(0) != MemorySegment.class || type.returnType() == void.class) {
            throw wrongType();
        }
        if (layout == null) {
            return new ConstantCallSite(throwUnsupportedHandle(
                    "Type is not supported on platform " + OS.current() + "/" + CPU.host(), type));
        }
        if (!(layout instanceof GroupLayout group) || !hasMember(group, fieldName)) {
            return new ConstantCallSite(throwUnsupportedHandle(
                    "Member " + fieldName + " is not available on platform " + OS.current() + "/" + CPU.host(), type));
        }
        MemoryLayout member = group.select(MemoryLayout.PathElement.groupElement(fieldName));
        if (!(member instanceof ValueLayout vl)) {
            throw new IllegalArgumentException("Member " + fieldName + " is not a scalar or pointer value layout");
        }
        AsType asType = AsType.valueOf(asTypeName);
        ValueLayout expected = storageLayoutOf(asType);
        if (vl.byteSize() != expected.byteSize()) {
            throw new IllegalArgumentException("Member " + fieldName + " layout byteSize " + vl.byteSize()
                    + " does not match AsType " + asType + " byteSize " + expected.byteSize());
        }
        long offset = group.byteOffset(MemoryLayout.PathElement.groupElement(fieldName));
        MethodHandle mh = MethodHandles.insertArguments(vl.varHandle().toMethodHandle(VarHandle.AccessMode.GET), 1, offset);
        MethodHandle conv = outputConvOfStorage(lookup, asType, type.returnType());
        if (conv != null) {
            mh = MethodHandles.filterReturnValue(mh, conv);
        }
        if (!mh.type().equals(type)) {
            throw wrongType(type, mh.type());
        }
        return new ConstantCallSite(mh);
    }

    /**
     * Invoke-dynamic bootstrap for writing a scalar or pointer member of a {@link Struct @Struct} or {@link Union @Union}.
     * The call site signature must be {@code (MemorySegment, FieldType) -> void}.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param fieldName the structure or union member name (must not be {@code null})
     * @param type the call site method type {@code (MemorySegment, T) -> void} (must not be {@code null})
     * @param layout the resolved group layout, or {@code null} if unsupported on this platform
     * @param asTypeName the {@link AsType} name for the member on this platform (must not be {@code null})
     * @return a call site which converts and writes the member value (not {@code null})
     */
    public static CallSite structSet(MethodHandles.Lookup lookup, String fieldName, MethodType type,
            MemoryLayout layout, String asTypeName) {
        if (type.parameterCount() != 2 || type.parameterType(0) != MemorySegment.class || type.returnType() != void.class) {
            throw wrongType();
        }
        if (layout == null) {
            return new ConstantCallSite(throwUnsupportedHandle(
                    "Type is not supported on platform " + OS.current() + "/" + CPU.host(), type));
        }
        if (!(layout instanceof GroupLayout group) || !hasMember(group, fieldName)) {
            return new ConstantCallSite(throwUnsupportedHandle(
                    "Member " + fieldName + " is not available on platform " + OS.current() + "/" + CPU.host(), type));
        }
        MemoryLayout member = group.select(MemoryLayout.PathElement.groupElement(fieldName));
        if (!(member instanceof ValueLayout vl)) {
            throw new IllegalArgumentException("Member " + fieldName + " is not a scalar or pointer value layout");
        }
        AsType asType = AsType.valueOf(asTypeName);
        ValueLayout expected = storageLayoutOf(asType);
        if (vl.byteSize() != expected.byteSize()) {
            throw new IllegalArgumentException("Member " + fieldName + " layout byteSize " + vl.byteSize()
                    + " does not match AsType " + asType + " byteSize " + expected.byteSize());
        }
        long offset = group.byteOffset(MemoryLayout.PathElement.groupElement(fieldName));
        MethodHandle mh = MethodHandles.insertArguments(vl.varHandle().toMethodHandle(VarHandle.AccessMode.SET), 1, offset);
        Class<?> valType = type.parameterType(1);
        MethodHandle conv = inputConvOfStorage(asType, valType);
        if (conv != null) {
            if (conv.type().parameterType(0) != valType) {
                conv = conv.asType(conv.type().changeParameterType(0, valType));
            }
            mh = MethodHandles.filterArguments(mh, 1, conv);
        }
        if (!mh.type().equals(type)) {
            throw wrongType(type, mh.type());
        }
        return new ConstantCallSite(mh);
    }

    /**
     * Invoke-dynamic bootstrap for reading an element from a contiguous native scalar or pointer array.
     * The call site signature must be {@code (MemorySegment, long) -> ElementType}.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param asTypeName the {@link AsType} name for the array elements (must not be {@code null})
     * @param type the call site method type {@code (MemorySegment, long) -> T} (must not be {@code null})
     * @return a call site which reads and converts the element at the given index (not {@code null})
     */
    public static CallSite arrayGet(MethodHandles.Lookup lookup, String asTypeName, MethodType type) {
        if (type.parameterCount() != 2 || type.parameterType(0) != MemorySegment.class
                || type.parameterType(1) != long.class || type.returnType() == void.class) {
            throw wrongType();
        }
        AsType asType = AsType.valueOf(asTypeName);
        ValueLayout vl = storageLayoutOf(asType);
        MethodHandle mh = MethodHandles.insertArguments(
                vl.arrayElementVarHandle().toMethodHandle(VarHandle.AccessMode.GET), 1, 0L);
        MethodHandle conv = outputConvOfStorage(lookup, asType, type.returnType());
        if (conv != null) {
            mh = MethodHandles.filterReturnValue(mh, conv);
        }
        if (!mh.type().equals(type)) {
            throw wrongType(type, mh.type());
        }
        return new ConstantCallSite(mh);
    }

    /**
     * Invoke-dynamic bootstrap for writing an element into a contiguous native scalar or pointer array.
     * The call site signature must be {@code (MemorySegment, long, ElementType) -> void}.
     *
     * @param lookup the caller lookup, provided by the JVM (must not be {@code null})
     * @param asTypeName the {@link AsType} name for the array elements (must not be {@code null})
     * @param type the call site method type {@code (MemorySegment, long, T) -> void} (must not be {@code null})
     * @return a call site which converts and writes the element at the given index (not {@code null})
     */
    public static CallSite arraySet(MethodHandles.Lookup lookup, String asTypeName, MethodType type) {
        if (type.parameterCount() != 3 || type.parameterType(0) != MemorySegment.class
                || type.parameterType(1) != long.class || type.returnType() != void.class) {
            throw wrongType();
        }
        AsType asType = AsType.valueOf(asTypeName);
        ValueLayout vl = storageLayoutOf(asType);
        MethodHandle mh = MethodHandles.insertArguments(
                vl.arrayElementVarHandle().toMethodHandle(VarHandle.AccessMode.SET), 1, 0L);
        Class<?> valType = type.parameterType(2);
        MethodHandle conv = inputConvOfStorage(asType, valType);
        if (conv != null) {
            if (conv.type().parameterType(0) != valType) {
                conv = conv.asType(conv.type().changeParameterType(0, valType));
            }
            mh = MethodHandles.filterArguments(mh, 2, conv);
        }
        if (!mh.type().equals(type)) {
            throw wrongType(type, mh.type());
        }
        return new ConstantCallSite(mh);
    }

    /**
     * Read a pointer at {@code offset} inside {@code segment} and reinterpret it to {@code targetLayout.byteSize()}
     * if non-null, returning {@link MemorySegment#NULL} if the stored address is zero.
     *
     * @param segment the enclosing segment (must not be {@code null})
     * @param offset the byte offset of the pointer field
     * @param targetLayout the target layout (must not be {@code null})
     * @return the reinterpreted target segment, or {@link MemorySegment#NULL} if the pointer is {@code NULL}
     */
    public static MemorySegment readStructPtr(MemorySegment segment, long offset, MemoryLayout targetLayout) {
        MemorySegment ptr = segment.get(ValueLayout.ADDRESS, offset);
        return reinterpretStruct(ptr, targetLayout);
    }

    /**
     * Read a struct pointer at element index {@code index} from a pointer array segment and reinterpret it
     * to {@code targetLayout.byteSize()}, returning {@link MemorySegment#NULL} if the stored address is zero.
     *
     * @param arraySegment the backing pointer array segment (must not be {@code null})
     * @param index the zero-based element index
     * @param targetLayout the target structure or union layout (must not be {@code null})
     * @return the reinterpreted target segment, or {@link MemorySegment#NULL} if the pointer is {@code NULL}
     */
    public static MemorySegment readStructPtrAtIndex(MemorySegment arraySegment, long index, MemoryLayout targetLayout) {
        MemorySegment ptr = arraySegment.getAtIndex(ValueLayout.ADDRESS, index);
        return reinterpretStruct(ptr, targetLayout);
    }

    /**
     * Copy a by-value structure or union from {@code src} into {@code dest} starting at byte offset {@code destOffset}.
     *
     * @param dest the destination segment (must not be {@code null})
     * @param destOffset the byte offset in {@code dest}
     * @param src the source structure or union segment (must not be {@code null})
     * @param layout the structure or union layout defining the byte size to copy (must not be {@code null})
     */
    public static void copyStruct(MemorySegment dest, long destOffset, MemorySegment src, MemoryLayout layout) {
        Assert.checkNotNullParam("dest", dest);
        Assert.checkNotNullParam("src", src);
        Assert.checkNotNullParam("layout", layout);
        MemorySegment.copy(src, 0L, dest, destOffset, layout.byteSize());
    }

    /**
     * Return {@link MemorySegment#NULL} when {@code segment} is {@code null}, otherwise {@code segment}.
     *
     * @param segment the candidate segment (may be {@code null})
     * @return a non-null {@link MemorySegment}
     */
    public static MemorySegment orNullSegment(MemorySegment segment) {
        return segment == null ? MemorySegment.NULL : segment;
    }

    /**
     * Determine whether a structure or native array backing segment represents C {@code NULL}
     * (either Java {@code null} or a native segment with address {@code 0L}).
     *
     * @param segment the candidate segment (may be {@code null})
     * @return {@code true} if {@code segment} is {@code null} or native with address {@code 0L}
     */
    public static boolean isNullSegment(MemorySegment segment) {
        return segment == null || (segment.isNative() && segment.address() == 0L);
    }

    /**
     * Compare two structure or native array backing segments, treating {@code null} and
     * {@link MemorySegment#NULL} identically, comparing native addresses for native segments,
     * and comparing reference identity for heap segments.
     *
     * @param a the first segment (may be {@code null})
     * @param b the second segment (may be {@code null})
     * @return {@code true} if both segments represent the same backing storage
     */
    public static boolean sameAddress(MemorySegment a, MemorySegment b) {
        boolean nullA = isNullSegment(a);
        boolean nullB = isNullSegment(b);
        if (nullA || nullB) {
            return nullA && nullB;
        }
        if (!a.isNative() || !b.isNative()) {
            return a == b;
        }
        return a.address() == b.address();
    }

    /**
     * Reinterpret a returned or loaded struct pointer {@link MemorySegment} to {@code targetLayout.byteSize()}
     * if it currently has zero byte size, returning {@link MemorySegment#NULL} if the pointer is {@code null}
     * or a native pointer whose address is zero.
     *
     * @param ptr the pointer segment (may be {@code null})
     * @param targetLayout the target layout (must not be {@code null})
     * @return the reinterpreted segment, or {@link MemorySegment#NULL} if {@code ptr} is null/zero
     */
    public static MemorySegment reinterpretStruct(MemorySegment ptr, MemoryLayout targetLayout) {
        if (ptr == null || (ptr.isNative() && ptr.address() == 0L)) {
            return MemorySegment.NULL;
        }
        if (!ptr.isNative()) {
            if (ptr.byteSize() < targetLayout.byteSize()) {
                throw new IllegalArgumentException(
                        "Heap segment byteSize " + ptr.byteSize() + " is smaller than required layout byteSize "
                                + targetLayout.byteSize());
            }
            return ptr;
        }
        return ptr.byteSize() == 0L ? ptr.reinterpret(targetLayout.byteSize()) : ptr;
    }

    /**
     * Reinterpret an unsized native array pointer {@link MemorySegment} so elements can be indexed,
     * returning {@link MemorySegment#NULL} if {@code ptr} is {@code null} or a native pointer with address zero.
     *
     * @param ptr the pointer segment (may be {@code null})
     * @return the indexable segment, or {@link MemorySegment#NULL} if {@code ptr} is null/zero
     */
    public static MemorySegment reinterpretArray(MemorySegment ptr) {
        if (ptr == null || (ptr.isNative() && ptr.address() == 0L)) {
            return MemorySegment.NULL;
        }
        return ptr.isNative() && ptr.byteSize() == 0L ? ptr.reinterpret(Long.MAX_VALUE) : ptr;
    }

    /**
     * Read a pointer-to-array field at {@code offset} inside {@code segment} and make it indexable,
     * returning {@link MemorySegment#NULL} if the stored address is zero.
     *
     * @param segment the enclosing segment (must not be {@code null})
     * @param offset the byte offset of the pointer field
     * @return the indexable array segment, or {@link MemorySegment#NULL} if the pointer is {@code NULL}
     */
    public static MemorySegment readArrayPtr(MemorySegment segment, long offset) {
        return reinterpretArray(segment.get(ValueLayout.ADDRESS, offset));
    }

    /**
     * Read a pointer-to-array element at {@code index} inside a pointer array segment and make it indexable,
     * returning {@link MemorySegment#NULL} if the stored address is zero.
     *
     * @param arraySegment the enclosing pointer array segment (must not be {@code null})
     * @param index the zero-based element index
     * @return the indexable array segment, or {@link MemorySegment#NULL} if the pointer is {@code NULL}
     */
    public static MemorySegment readArrayPtrAtIndex(MemorySegment arraySegment, long index) {
        return reinterpretArray(arraySegment.getAtIndex(ValueLayout.ADDRESS, index));
    }

    /**
     * Slice an embedded by-value structure or union member from {@code segment}.
     *
     * @param segment the enclosing segment (must not be {@code null})
     * @param offset the byte offset of the member
     * @param targetLayout the member layout (must not be {@code null})
     * @return the sliced member segment (not {@code null})
     */
    public static MemorySegment sliceStruct(MemorySegment segment, long offset, MemoryLayout targetLayout) {
        return segment.asSlice(offset, targetLayout.byteSize());
    }

    /**
     * Slice an inline array member from {@code segment}.
     *
     * @param segment the enclosing segment (must not be {@code null})
     * @param offset the byte offset of the inline array
     * @param elementLayout the leaf element layout (must not be {@code null})
     * @param totalElements the total number of leaf elements across all inline dimensions
     * @return the sliced array segment (not {@code null})
     */
    public static MemorySegment sliceArray(MemorySegment segment, long offset, MemoryLayout elementLayout, long totalElements) {
        return segment.asSlice(offset, elementLayout.byteSize() * totalElements);
    }

    /**
     * Slice a contiguous element or sub-array at {@code index} from a native array segment.
     *
     * @param arraySegment the backing native array segment (must not be {@code null})
     * @param index the zero-based element/sub-array index
     * @param elementLayout the leaf element layout (must not be {@code null})
     * @param strideCount the number of leaf elements per index step ({@code 1} for a 1D struct array)
     * @return the sliced element or sub-array segment (not {@code null})
     */
    public static MemorySegment sliceArrayElement(MemorySegment arraySegment, long index, MemoryLayout elementLayout,
            long strideCount) {
        long strideBytes = elementLayout.byteSize() * strideCount;
        return arraySegment.asSlice(index * strideBytes, strideBytes);
    }

    /**
     * Copy a by-value structure or union into element {@code index} of a contiguous struct/union array segment.
     *
     * @param arraySegment the destination array segment (must not be {@code null})
     * @param index the zero-based element index
     * @param src the source structure or union segment (must not be {@code null})
     * @param layout the structure or union layout (must not be {@code null})
     */
    public static void copyStructAtIndex(MemorySegment arraySegment, long index, MemorySegment src, MemoryLayout layout) {
        Assert.checkNotNullParam("arraySegment", arraySegment);
        Assert.checkNotNullParam("src", src);
        Assert.checkNotNullParam("layout", layout);
        long size = layout.byteSize();
        MemorySegment.copy(src, 0L, arraySegment, index * size, size);
    }

    /**
     * Read a C {@code char *} string pointer at {@code offset} inside {@code segment} using UTF-8,
     * returning {@code null} if the stored pointer address is zero.
     *
     * @param segment the enclosing segment (must not be {@code null})
     * @param offset the byte offset of the pointer field
     * @return the decoded string, or {@code null} if the pointer is {@code NULL}
     */
    public static String readString(MemorySegment segment, long offset) {
        return p2str(segment.get(ValueLayout.ADDRESS, offset));
    }

    /**
     * Read a C {@code char *} string pointer at {@code offset} inside {@code segment} using the given charset,
     * returning {@code null} if the stored pointer address is zero.
     *
     * @param segment the enclosing segment (must not be {@code null})
     * @param offset the byte offset of the pointer field
     * @param charset the character set (must not be {@code null})
     * @return the decoded string, or {@code null} if the pointer is {@code NULL}
     */
    public static String readString(MemorySegment segment, long offset, Charset charset) {
        MemorySegment ptr = segment.get(ValueLayout.ADDRESS, offset);
        if (ptr.address() == 0L) {
            return null;
        }
        return ptr.reinterpret(Long.MAX_VALUE).getString(0L, charset);
    }

    /**
     * Write a Java {@link String} into a C {@code char *} pointer field at {@code offset} using UTF-8
     * (allocated in an {@linkplain Arena#ofAuto() automatic arena}), or {@link MemorySegment#NULL} if {@code value}
     * is {@code null}.
     *
     * @param segment the enclosing segment (must not be {@code null})
     * @param offset the byte offset of the pointer field
     * @param value the string value (may be {@code null})
     */
    public static void writeString(MemorySegment segment, long offset, String value) {
        segment.set(ValueLayout.ADDRESS, offset, str2p(value));
    }

    /**
     * Write a Java {@link String} into a C {@code char *} pointer field at {@code offset} using the given charset
     * (allocated in an {@linkplain Arena#ofAuto() automatic arena}), or {@link MemorySegment#NULL} if {@code value}
     * is {@code null}.
     *
     * @param segment the enclosing segment (must not be {@code null})
     * @param offset the byte offset of the pointer field
     * @param value the string value (may be {@code null})
     * @param charset the character set (must not be {@code null})
     */
    public static void writeString(MemorySegment segment, long offset, String value, Charset charset) {
        segment.set(ValueLayout.ADDRESS, offset,
                value == null ? MemorySegment.NULL : Arena.ofAuto().allocateFrom(value, charset));
    }

    private static MethodHandle inputConvOfStorage(final AsType asType, final Class<?> type) {
        final String desc = storageDescOf(asType);
        final char dsChar = type.descriptorString().charAt(0);
        return switch (asType.name()) {
            case "u8", "stdc_unsigned_char" -> inputConvOfU8Byte(desc, 0, type, dsChar);
            case "stdc_char" -> stdc_char_is_signed ? inputConvOfS8(desc, 0, type, dsChar)
                    : inputConvOfU8Byte(desc, 0, type, dsChar);
            case "s8", "stdc_signed_char" -> inputConvOfS8(desc, 0, type, dsChar);
            case "u16", "stdc_unsigned_short" -> inputConvOfU16(desc, 0, type, dsChar);
            case "s16", "stdc_short" -> inputConvOfS16(desc, 0, type, dsChar);
            case "u32", "stdc_unsigned_int" -> inputConvOfU32(desc, 0, type, dsChar, false);
            case "s32", "stdc_int" -> inputConvOfS32(desc, 0, type, dsChar);
            case "stdc_long" -> stdc_long_is_64bit ? inputConvOfS64(desc, 0, type, dsChar)
                    : inputConvOfS32(desc, 0, type, dsChar);
            case "stdc_unsigned_long" -> stdc_long_is_64bit ? inputConvOfU64(desc, 0, type, dsChar)
                    : inputConvOfU32(desc, 0, type, dsChar, false);
            case "s64", "stdc_long_long", "off_t" -> inputConvOfS64(desc, 0, type, dsChar);
            case "u64", "stdc_unsigned_long_long" -> inputConvOfU64(desc, 0, type, dsChar);
            case "stdc_bool" -> inputConvOfBool(desc, 0, type, dsChar);
            case "stdc_wchar_t" -> stdc_wchar_is_signed
                    ? (stdc_wchar_is_32bit ? inputConvOfS32(desc, 0, type, dsChar) : inputConvOfS16(desc, 0, type, dsChar))
                    : (stdc_wchar_is_32bit ? inputConvOfU32(desc, 0, type, dsChar, false)
                            : inputConvOfU16(desc, 0, type, dsChar));
            case "intptr", "ssize_t" -> cpu_is_64bit ? inputConvOfS64(desc, 0, type, dsChar)
                    : inputConvOfS32(desc, 0, type, dsChar);
            case "uintptr", "size_t" -> cpu_is_64bit ? inputConvOfU64(desc, 0, type, dsChar)
                    : inputConvOfU32(desc, 0, type, dsChar, false);
            case "f32" -> inputConvOfF32(desc, 0, type, dsChar);
            case "f64" -> inputConvOfF64(desc, 0, type, dsChar);
            case "ptr" -> {
                if (type == String.class) {
                    yield staticMethod(Bootstraps.class, "str2p", "(Ljava/lang/String;)Ljava/lang/foreign/MemorySegment;",
                            false);
                } else if (type == MemorySegment.class) {
                    yield staticMethod(Bootstraps.class, "orNullSegment",
                            "(Ljava/lang/foreign/MemorySegment;)Ljava/lang/foreign/MemorySegment;", false);
                } else {
                    yield inputConvOfPtr(desc, 0, type);
                }
            }
            case "void_" -> throw new IllegalArgumentException("void_ has no storage layout");
            default -> throw new IllegalArgumentException("Unknown AsType: " + asType);
        };
    }

    private static MethodHandle outputConvOfStorage(final MethodHandles.Lookup lookup, final AsType asType,
            final Class<?> type) {
        final String desc = storageDescOf(asType);
        final char dsChar = type.descriptorString().charAt(0);
        return switch (asType.name()) {
            case "u8", "stdc_unsigned_char" -> outputConvOfU8Byte(lookup, desc, 0, type, dsChar);
            case "stdc_char" -> stdc_char_is_signed ? outputConvOfS8(lookup, desc, 0, type, dsChar)
                    : outputConvOfU8Byte(lookup, desc, 0, type, dsChar);
            case "ptr" -> type == String.class
                    ? staticMethod(Bootstraps.class, "p2str", "(Ljava/lang/foreign/MemorySegment;)Ljava/lang/String;", false)
                    : outputConvOfPtr(desc, 0, type);
            case "void_" -> throw new IllegalArgumentException("void_ has no storage layout");
            default -> outputConvOf(lookup, desc, 0, type);
        };
    }

    private static MethodHandle outputConvOfU8Byte(final MethodHandles.Lookup lookup, final String desc, final int offs,
            final Class<?> type, final char dsChar) {
        return switch (dsChar) {
            case 'Z' -> staticMethod(Bootstraps.class, "b2z", "(B)Z", false);
            case 'B' -> null;
            case 'S' -> staticMethod(Bootstraps.class, "b2ubs", "(B)S", false);
            case 'C' -> staticMethod(Bootstraps.class, "b2ubc", "(B)C", false);
            case 'I' -> staticMethod(Bootstraps.class, "b2ub", "(B)I", false);
            case 'J' -> staticMethod(Bootstraps.class, "b2ubl", "(B)J", false);
            case 'D' -> staticMethod(Bootstraps.class, "b2ubd", "(B)D", false);
            case 'F' -> staticMethod(Bootstraps.class, "b2ubf", "(B)F", false);
            case 'L' -> {
                if (NativeIntValued.class.isAssignableFrom(type)) {
                    yield MethodHandles.filterReturnValue(
                            staticMethod(Bootstraps.class, "b2ub", "(B)I", false),
                            ofNativeValueHandle(lookup, type));
                } else {
                    throw invalidTypeForDescType(desc, offs, type);
                }
            }
            default -> throw invalidTypeForDescType(desc, offs, type);
        };
    }

    private static String storageDescOf(final AsType asType) {
        return switch (asType.name()) {
            case "stdc_char" -> "c";
            case "stdc_signed_char" -> "sc";
            case "stdc_unsigned_char" -> "uc";
            case "stdc_short" -> "ss";
            case "stdc_unsigned_short" -> "us";
            case "stdc_int" -> "si";
            case "stdc_unsigned_int" -> "ui";
            case "stdc_long" -> "sl";
            case "stdc_unsigned_long" -> "ul";
            case "stdc_long_long", "s64", "off_t" -> "sJ";
            case "stdc_unsigned_long_long", "u64" -> "uJ";
            case "stdc_bool" -> "Z";
            case "stdc_wchar_t" -> "w";
            case "s8" -> "sB";
            case "s16" -> "sS";
            case "s32" -> "sI";
            case "u8" -> "uB";
            case "u16" -> "uS";
            case "u32" -> "uI";
            case "f32" -> "F";
            case "f64" -> "D";
            case "intptr", "ssize_t" -> "s*";
            case "uintptr", "size_t" -> "u*";
            case "ptr" -> "*";
            case "void_" -> "V";
            default -> throw new IllegalArgumentException("Unknown AsType: " + asType);
        };
    }

    private static void throwLinkError(String name) {
        throw new UnsatisfiedLinkError("Cannot link to unknown function `" + name + "`");
    }

    @SuppressWarnings("unused")
    private static Object throwUnsupported(String message) {
        throw new UnsupportedOperationException(message);
    }

    private static MethodHandle throwUnsupportedHandle(String message, MethodType type) {
        MethodHandle mh = MethodHandles.insertArguments(doThrowUnsupported, 0, message)
                .asType(MethodType.methodType(type.returnType()));
        return MethodHandles.dropArguments(mh, 0, type.parameterList());
    }

    static Error toError(final ReflectiveOperationException ex) {
        Error error = switch (ex) {
            case IllegalAccessException __ -> new IllegalAccessError(ex.getMessage());
            case NoSuchMethodException __ -> new NoSuchMethodError(ex.getMessage());
            default -> new InternalError(ex.toString());
        };
        error.setStackTrace(ex.getStackTrace());
        if (ex.getCause() != null) {
            error.initCause(ex.getCause());
        }
        return error;
    }

    private static final MethodHandle doThrow;
    private static final MethodHandle doThrowUnsupported;

    static {
        MethodHandles.Lookup lookup = lookup();
        try {
            doThrow = lookup.findStatic(Bootstraps.class, "throwLinkError", MethodType.methodType(void.class, String.class));
            doThrowUnsupported = lookup.findStatic(Bootstraps.class, "throwUnsupported",
                    MethodType.methodType(Object.class, String.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            throw toError(e);
        }
    }

    private static IllegalArgumentException wrongType() {
        return new IllegalArgumentException("Wrong type");
    }
}
