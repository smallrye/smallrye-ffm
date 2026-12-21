package io.smallrye.ffm.test;

import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import org.junit.jupiter.api.Test;

import io.smallrye.common.cpu.CPU;
import io.smallrye.common.os.OS;
import io.smallrye.ffm.As;
import io.smallrye.ffm.AsType;
import io.smallrye.ffm.FFM;
import io.smallrye.ffm.LayoutStrategy;
import io.smallrye.ffm.Link;
import io.smallrye.ffm.Out;
import io.smallrye.ffm.Struct;

/**
 * End-to-end integration tests invoking real {@code libc} functions ({@code gmtime_r}, {@code localtime_r},
 * {@code getifaddrs}, {@code freeifaddrs}) with {@code @Struct} types, plus unmatched runtime platform error tests.
 */
public final class LibcStructIntegrationTest {

    /**
     * Construct a new instance.
     */
    public LibcStructIntegrationTest() {
    }

    /**
     * C {@code struct tm} mapped via {@link LayoutStrategy#EXTERNAL} in {@code layouts.yaml}.
     */
    @Struct(layout = LayoutStrategy.EXTERNAL)
    public static class StructTm {
        @As(AsType.stdc_int)
        public int tm_sec;
        @As(AsType.stdc_int)
        public int tm_min;
        @As(AsType.stdc_int)
        public int tm_hour;
        @As(AsType.stdc_int)
        public int tm_mday;
        @As(AsType.stdc_int)
        public int tm_mon;
        @As(AsType.stdc_int)
        public int tm_year;
        @As(AsType.stdc_int)
        public int tm_wday;
        @As(AsType.stdc_int)
        public int tm_yday;
        @As(AsType.stdc_int)
        public int tm_isdst;
        @As(AsType.stdc_long)
        public long tm_gmtoff;
        public String tm_zone;
    }

    /**
     * POSIX {@code struct ifaddrs} with natural layout and recursive {@code ifa_next} pointer.
     */
    @Struct
    public static class StructIfaddrs {
        public StructIfaddrs ifa_next;
        public String ifa_name;
        @As(AsType.u32)
        public long ifa_flags;
        public MemorySegment ifa_addr;
        public MemorySegment ifa_netmask;
        public MemorySegment ifa_dstaddr;
        public MemorySegment ifa_data;
    }

    /**
     * External struct whose YAML rules do not match the current host OS/CPU.
     */
    @Struct(layout = LayoutStrategy.EXTERNAL)
    public static class UnmatchedPlatformStruct {
        public int onlyField;
    }

    @Link
    private static native StructTm gmtime_r(MemorySegment timep, StructTm result);

    @Link
    private static native StructTm localtime_r(MemorySegment timep, StructTm result);

    @Link
    private static native int getifaddrs(@Out StructIfaddrs[] ifap);

    @Link
    private static native void freeifaddrs(StructIfaddrs ifa);

    /**
     * Invoke {@code gmtime_r} and {@code localtime_r} against a known Unix timestamp
     * ({@code 1700000000L} = {@code 2023-11-14 22:13:20 UTC}).
     */
    @Test
    public void testStructTmWithGmtimeAndLocaltime() {
        assumeTrue(LibcStructIntegrationTest.class.getModule().isNativeAccessEnabled());
        assumeTrue(OS.current() != OS.WINDOWS && OS.current() != OS.Z);

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment timep = arena.allocateFrom(JAVA_LONG, 1_700_000_000L);
            StructTm utc = FFM.allocate(arena);
            StructTm returned = gmtime_r(timep, utc);

            assertFalse(returned == null);
            assertEquals(123, utc.tm_year); // 2023 - 1900
            assertEquals(10, utc.tm_mon); // November (0-based)
            assertEquals(14, utc.tm_mday);
            assertEquals(22, utc.tm_hour);
            assertEquals(13, utc.tm_min);
            assertEquals(20, utc.tm_sec);
            assertEquals(2, utc.tm_wday); // Tuesday
            assertEquals(0, utc.tm_isdst);
            assertEquals(0L, utc.tm_gmtoff);
            assertNotNull(utc.tm_zone);
            assertEquals(20, returned.tm_sec);
            assertEquals(123, returned.tm_year);

            StructTm local = FFM.allocate(arena);
            StructTm localRet = localtime_r(timep, local);
            assertFalse(localRet == null);
            assertTrue(local.tm_year >= 123);
            assertNotNull(local.tm_zone);
        }
    }

    /**
     * Invoke {@code getifaddrs} / {@code freeifaddrs} with {@code @Out StructIfaddrs[]} and walk
     * the linked list until {@code curr == null}.
     */
    @Test
    public void testGetifaddrsLinkedListTraversal() {
        assumeTrue(LibcStructIntegrationTest.class.getModule().isNativeAccessEnabled());
        assumeTrue(OS.current() == OS.MAC || OS.current() == OS.LINUX);

        StructIfaddrs[] out = new StructIfaddrs[1];
        int rc = getifaddrs(out);
        assertEquals(0, rc);
        StructIfaddrs head = out[0];
        try {
            int count = 0;
            boolean sawNamed = false;
            StructIfaddrs curr = head;
            while (curr != null) {
                count++;
                if (curr.ifa_name != null && !curr.ifa_name.isEmpty()) {
                    sawNamed = true;
                }
                curr = curr.ifa_next;
            }
            assertTrue(count > 0, "Expected at least one network interface from getifaddrs");
            assertTrue(sawNamed, "Expected at least one non-empty interface name");
        } finally {
            freeifaddrs(head);
        }
        // Passing null to freeifaddrs is valid in POSIX and passes MemorySegment.NULL
        freeifaddrs(null);
    }

    /**
     * Verify that an unmatched external platform fails fast at runtime with {@link UnsupportedOperationException}.
     */
    @Test
    public void testUnmatchedRuntimePlatformThrows() {
        assumeTrue(!(OS.current() == OS.Z && CPU.host() == CPU.s390));
        try (Arena arena = Arena.ofConfined()) {
            assertThrows(UnsupportedOperationException.class, () -> FFM.sizeof(UnmatchedPlatformStruct.class));
            assertThrows(UnsupportedOperationException.class, () -> {
                UnmatchedPlatformStruct s = FFM.allocate(arena);
                s.onlyField = 1;
            });
        }
    }
}
