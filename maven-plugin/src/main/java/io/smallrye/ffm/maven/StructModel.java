package io.smallrye.ffm.maven;

import static java.lang.constant.ConstantDescs.CD_Object;

import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.TypeAnnotation;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeInvisibleTypeAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Validated compile-time model of a {@code @Struct} or {@code @Union} class and its instance members.
 */
final class StructModel {
    static final ClassDesc CD_STRUCT = ClassDesc.of("io.smallrye.ffm.Struct");
    static final ClassDesc CD_UNION = ClassDesc.of("io.smallrye.ffm.Union");
    static final ClassDesc CD_BY_VALUE = ClassDesc.of("io.smallrye.ffm.ByValue");
    static final ClassDesc CD_LENGTH = ClassDesc.of("io.smallrye.ffm.Length");
    static final ClassDesc CD_AS = ClassDesc.of("io.smallrye.ffm.As");
    static final ClassDesc CD_NATIVE_INT_VALUED = ClassDesc.of("io.smallrye.ffm.NativeIntValued");
    static final ClassDesc CD_MEMORY_SEGMENT = ClassDesc.of("java.lang.foreign.MemorySegment");
    static final ClassDesc CD_STRING = ClassDesc.of("java.lang.String");

    private static final String DESC_STRUCT = CD_STRUCT.descriptorString();
    private static final String DESC_UNION = CD_UNION.descriptorString();
    private static final String DESC_BY_VALUE = CD_BY_VALUE.descriptorString();
    private static final String DESC_LENGTH = CD_LENGTH.descriptorString();
    private static final String DESC_AS = CD_AS.descriptorString();

    private static final Set<String> INTEGER_AND_BOOL_AS_TYPES = Set.of(
            "stdc_char", "stdc_signed_char", "stdc_unsigned_char",
            "stdc_short", "stdc_unsigned_short",
            "stdc_int", "stdc_unsigned_int",
            "stdc_long", "stdc_unsigned_long",
            "stdc_long_long", "stdc_unsigned_long_long",
            "stdc_bool", "stdc_wchar_t",
            "s8", "s16", "s32", "s64",
            "u8", "u16", "u32", "u64",
            "intptr", "uintptr", "ssize_t", "size_t", "off_t");

    private static final Set<String> NUMERIC_AND_BOOL_AS_TYPES = Set.of(
            "stdc_char", "stdc_signed_char", "stdc_unsigned_char",
            "stdc_short", "stdc_unsigned_short",
            "stdc_int", "stdc_unsigned_int",
            "stdc_long", "stdc_unsigned_long",
            "stdc_long_long", "stdc_unsigned_long_long",
            "stdc_bool", "stdc_wchar_t",
            "s8", "s16", "s32", "s64",
            "u8", "u16", "u32", "u64",
            "f32", "f64",
            "intptr", "uintptr", "ssize_t", "size_t", "off_t");

    private final ClassDesc classDesc;
    private final Kind kind;
    private final Strategy strategy;
    private final List<MemberModel> members;
    private final Map<String, MemberModel> membersByName;

    private StructModel(ClassDesc classDesc, Kind kind, Strategy strategy, List<MemberModel> members) {
        this.classDesc = classDesc;
        this.kind = kind;
        this.strategy = strategy;
        this.members = List.copyOf(members);
        Map<String, MemberModel> byName = new LinkedHashMap<>();
        for (MemberModel member : members) {
            byName.put(member.name(), member);
        }
        this.membersByName = Map.copyOf(byName);
    }

    /**
     * Inspect a {@link ClassModel} to determine whether it is a {@code @Struct} or {@code @Union},
     * and if so parse and validate its declaration and fields.
     *
     * @param cm the class model (must not be {@code null})
     * @param index the classpath index for resolving referenced enums/structs (must not be {@code null})
     * @return the parsed {@link StructModel}, or empty if {@code cm} is neither {@code @Struct} nor {@code @Union}
     */
    static Optional<StructModel> tryParse(ClassModel cm, ClassPathIndex index) {
        Optional<RuntimeInvisibleAnnotationsAttribute> ria = cm.findAttribute(Attributes.runtimeInvisibleAnnotations());
        if (ria.isEmpty()) {
            return Optional.empty();
        }
        Annotation structAnn = null;
        Annotation unionAnn = null;
        for (Annotation ann : ria.get().annotations()) {
            String annDesc = ann.className().stringValue();
            if (DESC_STRUCT.equals(annDesc)) {
                structAnn = ann;
            } else if (DESC_UNION.equals(annDesc)) {
                unionAnn = ann;
            }
        }
        if (structAnn == null && unionAnn == null) {
            return Optional.empty();
        }
        ClassDesc classDesc = cm.thisClass().asSymbol();
        String binaryName = ClassPathIndex.binaryName(classDesc);
        if (structAnn != null && unionAnn != null) {
            throw new IllegalArgumentException(binaryName + " cannot be annotated with both @Struct and @Union");
        }
        if (cm.flags().has(AccessFlag.INTERFACE) || cm.flags().has(AccessFlag.ENUM)
                || cm.flags().has(AccessFlag.ANNOTATION) || cm.flags().has(AccessFlag.ABSTRACT)) {
            throw new IllegalArgumentException(
                    binaryName + " annotated with @Struct/@Union must be a concrete class");
        }
        ClassDesc superDesc = cm.superclass().map(ce -> ce.asSymbol()).orElse(CD_Object);
        if (!CD_Object.equals(superDesc)) {
            throw new IllegalArgumentException(
                    binaryName + " annotated with @Struct/@Union must directly extend java.lang.Object (found "
                            + ClassPathIndex.binaryName(superDesc) + ")");
        }

        Kind kind = structAnn != null ? Kind.STRUCT : Kind.UNION;
        Strategy strategy = readStrategy(structAnn != null ? structAnn : unionAnn);

        List<MemberModel> members = new ArrayList<>();
        for (FieldModel fm : cm.fields()) {
            if (fm.flags().has(AccessFlag.STATIC)) {
                continue;
            }
            members.add(parseMember(binaryName, fm, index));
        }
        if (members.isEmpty()) {
            throw new IllegalArgumentException(binaryName + " must declare at least one non-static member field");
        }
        return Optional.of(new StructModel(classDesc, kind, strategy, members));
    }

    /**
     * Check whether {@code cm} carries {@code @Struct} or {@code @Union} without full validation.
     *
     * @param cm the class model
     * @return {@code true} if {@code cm} is a struct or union class
     */
    static boolean isStructOrUnion(ClassModel cm) {
        Optional<RuntimeInvisibleAnnotationsAttribute> ria = cm.findAttribute(Attributes.runtimeInvisibleAnnotations());
        if (ria.isEmpty()) {
            return false;
        }
        for (Annotation ann : ria.get().annotations()) {
            String annDesc = ann.className().stringValue();
            if (DESC_STRUCT.equals(annDesc) || DESC_UNION.equals(annDesc)) {
                return true;
            }
        }
        return false;
    }

    private static Strategy readStrategy(Annotation ann) {
        for (AnnotationElement el : ann.elements()) {
            if ("layout".equals(el.name().stringValue())
                    && el.value() instanceof AnnotationValue.OfEnum oe) {
                return Strategy.valueOf(oe.constantName().stringValue());
            }
        }
        return Strategy.NATURAL;
    }

    private static MemberModel parseMember(String ownerBinaryName, FieldModel fm, ClassPathIndex index) {
        String fieldName = fm.fieldName().stringValue();
        String ctx = ownerBinaryName + "." + fieldName;
        ClassDesc fieldType = fm.fieldTypeSymbol();

        int arrayRank = 0;
        ClassDesc leafDesc = fieldType;
        while (leafDesc.isArray()) {
            arrayRank++;
            leafDesc = leafDesc.componentType();
        }

        long[] inlineLengths = new long[arrayRank];
        for (int i = 0; i < arrayRank; i++) {
            inlineLengths[i] = -1L;
        }
        String explicitAs = null;
        boolean leafByValue = false;

        Optional<RuntimeInvisibleTypeAnnotationsAttribute> rita = fm
                .findAttribute(Attributes.runtimeInvisibleTypeAnnotations());
        if (rita.isPresent()) {
            for (TypeAnnotation ta : rita.get().annotations()) {
                if (ta.targetInfo().targetType() != TypeAnnotation.TargetType.FIELD) {
                    continue;
                }
                int depth = arrayDepth(ta.targetPath(), ctx);
                String annDesc = ta.annotation().className().stringValue();
                if (DESC_LENGTH.equals(annDesc)) {
                    if (depth >= arrayRank) {
                        throw new IllegalArgumentException(
                                "@Length on " + ctx + " must be applied to an array dimension");
                    }
                    if (inlineLengths[depth] > 0L) {
                        throw new IllegalArgumentException("Duplicate @Length on dimension " + depth + " of " + ctx);
                    }
                    long len = readLengthValue(ta.annotation(), ctx);
                    if (len <= 0L) {
                        throw new IllegalArgumentException("@Length on " + ctx + " must be positive, got " + len);
                    }
                    inlineLengths[depth] = len;
                } else if (DESC_AS.equals(annDesc)) {
                    if (depth != arrayRank) {
                        throw new IllegalArgumentException(
                                "@As on " + ctx + " must be applied to the leaf element type");
                    }
                    if (explicitAs != null) {
                        throw new IllegalArgumentException("Duplicate @As on " + ctx);
                    }
                    explicitAs = readAsName(ta.annotation(), ctx);
                } else if (DESC_BY_VALUE.equals(annDesc)) {
                    if (depth != arrayRank) {
                        throw new IllegalArgumentException(
                                "@ByValue on " + ctx + " must be applied to the leaf type");
                    }
                    if (leafByValue) {
                        throw new IllegalArgumentException("Duplicate @ByValue on " + ctx);
                    }
                    leafByValue = true;
                }
            }
        }

        LeafKind leafKind = classifyLeaf(leafDesc, index, ctx);
        String defaultAs = defaultAsTypeForLeaf(leafKind, leafDesc);
        String asTypeName = explicitAs != null ? explicitAs : defaultAs;
        validateLeafTypeAndAnnotations(ctx, leafKind, leafDesc, arrayRank, inlineLengths, leafByValue, explicitAs);

        if (arrayRank == 0) {
            MemberKind kind = switch (leafKind) {
                case PRIMITIVE -> MemberKind.PRIMITIVE;
                case ENUM -> MemberKind.ENUM;
                case STRING -> MemberKind.STRING;
                case MEMORY_SEGMENT -> MemberKind.MEMORY_SEGMENT;
                case STRUCT -> leafByValue ? MemberKind.STRUCT_BY_VALUE : MemberKind.STRUCT_PTR;
            };
            return new MemberModel(fieldName, fieldType, kind, leafByValue ? null : asTypeName,
                    leafDesc, leafKind, 0, inlineLengths, leafByValue);
        } else {
            return new MemberModel(fieldName, fieldType, MemberKind.ARRAY, asTypeName,
                    leafDesc, leafKind, arrayRank, inlineLengths, leafByValue);
        }
    }

    private static int arrayDepth(List<TypeAnnotation.TypePathComponent> path, String ctx) {
        int depth = 0;
        boolean sawInner = false;
        for (TypeAnnotation.TypePathComponent comp : path) {
            switch (comp.typePathKind()) {
                case ARRAY -> {
                    if (sawInner) {
                        throw new IllegalArgumentException(
                                "Unexpected ARRAY path component after INNER_TYPE on " + ctx);
                    }
                    depth++;
                }
                case INNER_TYPE -> sawInner = true;
                default -> throw new IllegalArgumentException(
                        "Unsupported type annotation path " + comp.typePathKind() + " on " + ctx);
            }
        }
        return depth;
    }

    private static long readLengthValue(Annotation ann, String ctx) {
        for (AnnotationElement el : ann.elements()) {
            if ("value".equals(el.name().stringValue())) {
                if (el.value() instanceof AnnotationValue.OfLong ol) {
                    return ol.longValue();
                }
                if (el.value() instanceof AnnotationValue.OfInt oi) {
                    return oi.intValue();
                }
            }
        }
        throw new IllegalArgumentException("Missing @Length value on " + ctx);
    }

    private static String readAsName(Annotation ann, String ctx) {
        for (AnnotationElement el : ann.elements()) {
            if ("value".equals(el.name().stringValue()) && el.value() instanceof AnnotationValue.OfEnum oe) {
                String name = oe.constantName().stringValue();
                if ("void_".equals(name)) {
                    throw new IllegalArgumentException("@As(void_) is not allowed on field " + ctx);
                }
                return name;
            }
        }
        throw new IllegalArgumentException("Missing @As value on " + ctx);
    }

    private static LeafKind classifyLeaf(ClassDesc leafDesc, ClassPathIndex index, String ctx) {
        if (leafDesc.isPrimitive()) {
            if ("V".equals(leafDesc.descriptorString())) {
                throw new IllegalArgumentException("Invalid void field type on " + ctx);
            }
            return LeafKind.PRIMITIVE;
        }
        if (CD_STRING.equals(leafDesc)) {
            return LeafKind.STRING;
        }
        if (CD_MEMORY_SEGMENT.equals(leafDesc)) {
            return LeafKind.MEMORY_SEGMENT;
        }
        Optional<ClassModel> cmOpt = index.findClass(leafDesc);
        if (cmOpt.isPresent()) {
            ClassModel cm = cmOpt.get();
            if (isStructOrUnion(cm)) {
                return LeafKind.STRUCT;
            }
            if (cm.flags().has(AccessFlag.ENUM) && index.implementsInterface(leafDesc, CD_NATIVE_INT_VALUED)) {
                return LeafKind.ENUM;
            }
        }
        throw new IllegalArgumentException(
                "Unsupported field leaf type " + ClassPathIndex.binaryName(leafDesc) + " on " + ctx
                        + " (must be primitive, NativeIntValued enum, String, MemorySegment, or @Struct/@Union)");
    }

    private static String defaultAsTypeForLeaf(LeafKind leafKind, ClassDesc leafDesc) {
        return switch (leafKind) {
            case PRIMITIVE -> switch (leafDesc.descriptorString()) {
                case "Z" -> "stdc_bool";
                case "B" -> "s8";
                case "S" -> "s16";
                case "C" -> "u16";
                case "I" -> "s32";
                case "J" -> "s64";
                case "F" -> "f32";
                case "D" -> "f64";
                default -> throw new IllegalStateException("Unexpected primitive: " + leafDesc);
            };
            case ENUM -> "stdc_int";
            case STRING, MEMORY_SEGMENT, STRUCT -> "ptr";
        };
    }

    private static void validateLeafTypeAndAnnotations(String ctx, LeafKind leafKind, ClassDesc leafDesc,
            int arrayRank, long[] inlineLengths, boolean leafByValue, String explicitAs) {
        if (leafByValue && (leafKind == LeafKind.STRING || leafKind == LeafKind.MEMORY_SEGMENT)) {
            throw new IllegalArgumentException("@ByValue is not supported on String or MemorySegment field " + ctx);
        }
        if (explicitAs != null) {
            validateAsCompatibleWithLeaf(ctx, leafKind, leafByValue, arrayRank, explicitAs);
        }
        if (arrayRank == 0) {
            if (leafByValue && leafKind != LeafKind.STRUCT) {
                throw new IllegalArgumentException("@ByValue on " + ctx + " is only valid on @Struct/@Union or inline arrays");
            }
            return;
        }
        // Validate dimension @Length placement
        boolean sawUnsized = false;
        for (int d = 0; d < arrayRank; d++) {
            if (inlineLengths[d] > 0) {
                if (sawUnsized) {
                    throw new IllegalArgumentException(
                            "Invalid @Length on inner dimension " + d + " of " + ctx
                                    + " when outer dimension has no @Length");
                }
            } else {
                sawUnsized = true;
            }
        }
        boolean outerInline = inlineLengths[0] > 0;
        if (leafByValue) {
            if (outerInline) {
                for (int d = 0; d < arrayRank; d++) {
                    if (inlineLengths[d] <= 0) {
                        throw new IllegalArgumentException(
                                "All dimensions of @ByValue inline array " + ctx + " must specify @Length");
                    }
                }
            } else {
                // Only valid for `@ByValue StructFoo[]` (pointer to contiguous StructFoo buffer)
                if (leafKind != LeafKind.STRUCT || arrayRank != 1) {
                    throw new IllegalArgumentException(
                            "@ByValue on unsized array " + ctx
                                    + " is only valid on 1D @Struct/@Union arrays (or add @Length on all dimensions)");
                }
            }
        } else if (outerInline) {
            // Inline array of pointers (no @ByValue on leaf):
            // Only valid when the element at the first unsized dim (or the leaf itself) is a pointer type.
            boolean lastDimInline = inlineLengths[arrayRank - 1] > 0;
            if (lastDimInline && (leafKind == LeafKind.PRIMITIVE || leafKind == LeafKind.ENUM)) {
                throw new IllegalArgumentException(
                        "Inline primitive/enum array " + ctx + " with @Length must be annotated with @ByValue");
            }
        }
    }

    /**
     * Validate that an {@code AsType} name is compatible with this field's Java leaf type.
     *
     * @param ctx error context
     * @param asTypeName the {@code AsType} enum constant name
     */
    void validateMemberAsOverride(MemberModel member, String asTypeName) {
        String ctx = binaryName() + "." + member.name();
        validateAsCompatibleWithLeaf(ctx, member.leafKind(), member.leafByValue(), member.arrayRank(), asTypeName);
    }

    private static void validateAsCompatibleWithLeaf(String ctx, LeafKind leafKind, boolean leafByValue,
            int arrayRank, String asTypeName) {
        if ("void_".equals(asTypeName)) {
            throw new IllegalArgumentException("@As(void_) is not allowed on field " + ctx);
        }
        switch (leafKind) {
            case PRIMITIVE -> {
                if (!NUMERIC_AND_BOOL_AS_TYPES.contains(asTypeName)) {
                    throw new IllegalArgumentException(
                            "Incompatible AsType '" + asTypeName + "' for primitive field " + ctx);
                }
            }
            case ENUM -> {
                if (!INTEGER_AND_BOOL_AS_TYPES.contains(asTypeName)) {
                    throw new IllegalArgumentException(
                            "Incompatible AsType '" + asTypeName + "' for NativeIntValued enum field " + ctx);
                }
            }
            case STRING, MEMORY_SEGMENT -> {
                if (!"ptr".equals(asTypeName)) {
                    throw new IllegalArgumentException(
                            "Incompatible AsType '" + asTypeName + "' for pointer field " + ctx + " (only 'ptr' is allowed)");
                }
            }
            case STRUCT -> {
                if (leafByValue && (arrayRank == 0 || arrayRank > 0)) {
                    throw new IllegalArgumentException(
                            "@As cannot be applied to @ByValue struct/union field " + ctx);
                }
                if (!"ptr".equals(asTypeName)) {
                    throw new IllegalArgumentException(
                            "Incompatible AsType '" + asTypeName + "' for struct pointer field " + ctx
                                    + " (only 'ptr' is allowed)");
                }
            }
        }
    }

    ClassDesc classDesc() {
        return classDesc;
    }

    String binaryName() {
        return ClassPathIndex.binaryName(classDesc);
    }

    Kind kind() {
        return kind;
    }

    Strategy strategy() {
        return strategy;
    }

    List<MemberModel> members() {
        return members;
    }

    MemberModel member(String name) {
        return membersByName.get(name);
    }

    enum Kind {
        STRUCT,
        UNION
    }

    enum Strategy {
        NATURAL,
        EXTERNAL
    }

    enum MemberKind {
        PRIMITIVE,
        ENUM,
        STRING,
        MEMORY_SEGMENT,
        STRUCT_PTR,
        STRUCT_BY_VALUE,
        ARRAY
    }

    enum LeafKind {
        PRIMITIVE,
        ENUM,
        STRING,
        MEMORY_SEGMENT,
        STRUCT
    }

    /**
     * Metadata for one instance field of a {@code @Struct} or {@code @Union}.
     *
     * @param name field name
     * @param fieldType Java field type descriptor
     * @param kind member classification
     * @param asTypeName resolved {@code AsType} name for value/pointer elements (or {@code null} for {@code @ByValue} struct)
     * @param leafClass leaf {@link ClassDesc}
     * @param leafKind leaf type classification
     * @param arrayRank array dimension count ({@code 0} for scalar)
     * @param inlineLengths per-dimension {@code @Length} values ({@code -1} for unsized dimensions)
     * @param leafByValue {@code true} if {@code @ByValue} is present on the leaf type
     */
    record MemberModel(String name, ClassDesc fieldType, MemberKind kind, String asTypeName,
            ClassDesc leafClass, LeafKind leafKind, int arrayRank, long[] inlineLengths, boolean leafByValue) {

        boolean isInlineArray() {
            return arrayRank > 0 && inlineLengths[0] > 0L;
        }

        boolean isInlinePointerArray() {
            return isInlineArray() && (inlineLengths[arrayRank - 1] < 0L || !leafByValue);
        }

        boolean isByValueStructEmbedding() {
            return kind == MemberKind.STRUCT_BY_VALUE
                    || (kind == MemberKind.ARRAY && isInlineArray() && leafByValue && leafKind == LeafKind.STRUCT);
        }

        long totalInlineElementCount() {
            long total = 1L;
            for (long len : inlineLengths) {
                if (len <= 0L) {
                    break;
                }
                total *= len;
            }
            return total;
        }
    }
}
