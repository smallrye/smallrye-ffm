package io.smallrye.ffm.maven;

import java.util.ArrayList;
import java.util.List;

import io.smallrye.common.cpu.CPU;
import io.smallrye.common.os.OS;

/**
 * Build-time platform size, alignment, and matcher utilities matching {@code Bootstraps} semantics
 * across all supported {@link OS} and {@link CPU} targets.
 */
final class PlatformSpecs {
    private static final List<Target> ALL_TARGETS = buildAllTargets();

    private PlatformSpecs() {
    }

    /**
     * All concrete {@code (OS, CPU)} combinations used for multi-platform build-time validation.
     *
     * @return the immutable list of target platforms
     */
    static List<Target> allTargets() {
        return ALL_TARGETS;
    }

    private static List<Target> buildAllTargets() {
        List<Target> targets = new ArrayList<>();
        for (OS os : OS.values()) {
            if (os == OS.OTHER) {
                continue;
            }
            for (CPU cpu : CPU.values()) {
                if (cpu.isUnknown()) {
                    continue;
                }
                targets.add(new Target(os, cpu));
            }
        }
        return List.copyOf(targets);
    }

    /**
     * Compute the storage byte size and natural byte alignment of an {@code AsType} on a target platform,
     * matching {@code Bootstraps.storageLayoutOf}.
     *
     * @param asTypeName the {@code AsType} enum constant name
     * @param target the target platform
     * @return the size and natural alignment
     */
    static SizeAlign storageSizeAlign(String asTypeName, Target target) {
        return switch (asTypeName) {
            case "stdc_char", "stdc_signed_char", "stdc_unsigned_char", "s8", "u8", "stdc_bool" -> SizeAlign.of(1L);
            case "stdc_short", "stdc_unsigned_short", "s16", "u16" -> SizeAlign.of(2L);
            case "stdc_int", "stdc_unsigned_int", "s32", "u32", "f32" -> SizeAlign.of(4L);
            case "stdc_long", "stdc_unsigned_long" ->
                SizeAlign.of(target.os() != OS.WINDOWS && target.cpu().pointerSizeBytes() == 8 ? 8L : 4L);
            case "stdc_long_long", "stdc_unsigned_long_long", "s64", "u64", "off_t", "f64" -> SizeAlign.of(8L);
            case "stdc_wchar_t" -> {
                boolean is16Bit = target.os() == OS.WINDOWS || target.os() == OS.Z
                        || (target.os() == OS.AIX && target.cpu().pointerSizeBytes() == 4);
                yield SizeAlign.of(is16Bit ? 2L : 4L);
            }
            case "intptr", "uintptr", "ssize_t", "size_t", "ptr" -> SizeAlign.of(target.cpu().pointerSizeBytes());
            default -> throw new IllegalArgumentException("Unsupported AsType for storage layout: " + asTypeName);
        };
    }

    /**
     * Evaluate a platform expression list (matching {@code Bootstraps.matchesSpec}) against a concrete token.
     *
     * @param spec the spec string ({@code *}, comma-separated values, or {@code !excluded})
     * @param actual the actual {@link OS} or {@link CPU} name
     * @return {@code true} if matched
     */
    static boolean matchesSpec(String spec, String actual) {
        if (spec == null || spec.isEmpty() || spec.equals("*")) {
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
                if (excluded.equalsIgnoreCase(actual)) {
                    return false;
                }
            } else {
                hasPositive = true;
                if (token.equals("*") || token.equalsIgnoreCase(actual)) {
                    matchedPositive = true;
                }
            }
        }
        return !hasPositive || matchedPositive;
    }

    /**
     * A target OS/CPU combination.
     *
     * @param os the operating system
     * @param cpu the CPU architecture
     */
    record Target(OS os, CPU cpu) {
        @Override
        public String toString() {
            return os + "/" + cpu;
        }
    }

    /**
     * Byte size and alignment pair.
     *
     * @param size byte size
     * @param align byte alignment (power of 2)
     */
    record SizeAlign(long size, long align) {
        static SizeAlign of(long sizeAndAlign) {
            return new SizeAlign(sizeAndAlign, sizeAndAlign);
        }
    }
}
