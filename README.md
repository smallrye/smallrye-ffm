# SmallRye FFM

## Overview

SmallRye FFM is a utility to simplify usage of the Java FFM API.
It is used by way of an API module plus a build system plugin.

Using the SmallRye FFM API, native functions can be modelled using the `native` method feature of the Java language.
The build system plugin replaces these methods with methods which use the special `invokedynamic` JVM instruction to lazily link to native functions.

## Usage

### Maven

To use SmallRye FFM, the API artifact dependency and the build system plugin must be added to build.

To add the API dependency using Maven, add the following to the `dependencies` section of your project `pom.xml`:

```xml
<dependency>
    <groupId>io.smallrye.ffm</groupId>
    <artifactId>smallrye-ffm</artifactId>
    <version>LATEST</version>
</dependency>
```

You should replace `LATEST` with the latest release version in order to ensure a stable build.

To add the plugin using Maven, add the following to the `plugins` sub-element of the `build` section of your project `pom.xml`:

```xml
<plugin>
    <groupId>io.smallrye.ffm</groupId>
    <artifactId>smallrye-ffm-maven-plugin</artifactId>
    <version>LATEST</version>
    <executions>
        <execution>
            <id>ffm</id>
            <goals>
                <goal>transform</goal>
            </goals>
        </execution>
        <execution>
            <id>ffm-test</id>
            <goals>
                <goal>transform-test</goal>
            </goals>
        </execution>
    </executions>
</plugin>
```

Again, you should replace `LATEST` with the latest release version in order to ensure a stable build.

#### GraalVM native image

A GraalVM native image needs each downcall shape to be registered at build time.
The plugin can write this registration for the downcalls linked by the transformed classes.
It is off by default; to turn it on, set the `generateGraalVMNativeMetadata` parameter in the plugin `configuration`,
or the `smallrye.ffm.generateGraalVMNativeMetadata` property, to `true`:

```xml
<configuration>
    <generateGraalVMNativeMetadata>true</generateGraalVMNativeMetadata>
</configuration>
```

The plugin then writes `META-INF/native-image/<groupId>/<artifactId>/smallrye-ffm/reachability-metadata.json`
in the classes directory, with only the `foreign` section.
The file is in a directory of its own, so any other metadata (for reflection, resources, and so on, whether
written by hand or by another tool) belongs in other files; native-image reads every `reachability-metadata.json`
file below `META-INF/native-image` on the class path and combines them.
The plugin never replaces or deletes a file at that location which it did not write; the build fails instead.

### Native function methods

To declare a native function method, create a `native` method in your class
(it can be a `static` method or an instance method)
and annotate it with the `@Link` annotation.

```java
// simple example: call the libc `cosf` function
@Link
private static native float cosf(float value);
```

The first invocation of this method will link the call site before invoking the function.
Subsequent invocations will directly invoke the function through the linked downcall method handle.
If the function cannot be linked, calling the native method will result in an `UnsatisfiedLinkError` being thrown.

### Types and `@As`

The C ABI and calling conventions allow a high degree of variability between platforms.
Basic C types, such as `int` or `long`, may have different sizes between platforms.
Additionally, the signedness of `char` is highly platform-dependent.
The ABI for certain OSes and/or CPUs may also specify special rules for handling certain value types.

Therefore, to ensure correct operation, it is usually necessary to declare the C type of each
function argument and the function return value.
This allows SmallRye FFM to apply the correct integer conversion at link time to ensure correct operation.
This can be accomplished using the `@As` annotation.

The `@As` annotation takes a single value which corresponds to the native C type to use for a given argument
or the method return value.

The following example specifies the type of both the argument and return type of a function
to correspond to the C `long int` type, whose size is platform-dependent.

```java
// example of specifying explicit types
@Link
@As(stdc_long)
private static native long labs(@As(stdc_long) long value);
```

### Supported types

The full set of supported types is found and documented in the `AsType` enumeration.
Some of the more frequently useful types are:

* `stdc_char` - the C `char` type
* `stdc_unsigned_char` - the C `unsigned char` type
* `stdc_int` - the C signed `int` type, also useful for `enum` type arguments
* `stdc_unsigned_int` - the C `unsigned int` type
* `f32` - a 32-bit float type (usable for the C type `float`)
* `f64` - a 64-bit float type (usable for the C type `double`)
* `intptr` and `uintptr` - signed and unsigned pointer-sized integer (usable for the standard C types `intptr_t` and `uintptr_t`)
* `size_t` and `ssize_t` - unsigned and signed integers frequently used in standard C and POSIX functions
* `ptr` - a pointer value (use this in conjunction with `MemorySegment`, `String`, or primitive arrays)

By default, this is the mapping of Java types to `AsType` constants:

* `byte` - `AsType.s8`
* `short` - `AsType.s16`
* `char` - `AsType.u16`
* `int` - `AsType.s32`
* `long` - `AsType.s64`
* `boolean` - `AsType.stdc_bool`
* `float` - `AsType.f32`
* `double` - `AsType.f64`
* `MemorySegment`, primitive arrays, and `String` - `AsType.ptr`
* `String[]` - `AsType.ptr`, to an array of `char *` (see below)

A `String[]` is passed as a native array of `char *` with one element per array element.
Unless the parameter is annotated with `@Out` but not `@In`, each element is copied as a `NUL`-terminated string
(in the `@AsCharset` charset, UTF-8 by default), or passed as `NULL` if it is `null`,
and the array is followed by one more `NULL` element, so that it can also be passed to functions which expect
a `NULL`-terminated array such as `argv`; a `null` array is passed as `NULL`.
For `@Out` only, the native array is zero-filled for the function to fill in.
Unless the parameter is annotated with `@In` but not `@Out`, each element is read back after the call as a `String`,
or `null` for a `NULL` pointer.
A `String[]` parameter without `@In` or `@Out` is both, and the plugin warns about it:
if the function frees or replaces the strings, reading them back can crash the JVM or corrupt memory.

The plugin fails the build for a parameter or return type which it cannot map, such as `Object` or `List`.

### Arrays, heap segments, and strings

Primitive arrays, heap `MemorySegment`s (those which are not native), and `String`s are copied into native memory
for the duration of the call unless they are annotated with `@Out` but not `@In`, and arrays and heap segments are copied back after it unless they are annotated `@In` but not `@Out`.
The copy is allocated from a confined arena which is closed when the method returns,
or from the `Arena` or `SegmentAllocator` parameter of the method if it has one.

So when a native function keeps a pointer after it returns, such as a buffer which it reads later,
pass a native `MemorySegment` from an arena which lives as long as the native code uses the pointer
(or give the method an `Arena` parameter), not an array:

```java
// libvips decodes the image from the buffer later, so the buffer must outlive the call
@Link
private static native MemorySegment vips_image_new_from_buffer(MemorySegment buf, @As(size_t) long len,
        String options, @Variadic MemorySegment end);

MemorySegment buf = imageArena.allocateFrom(ValueLayout.JAVA_BYTE, jpeg);
MemorySegment image = vips_image_new_from_buffer(buf, buf.byteSize(), "", MemorySegment.NULL);
```

A native `MemorySegment` is passed as it is.
With `@Critical(heap = true)`, arrays and heap segments are passed without a copy, and the pointer is only valid
during the call.

### Upcalls

Some C functions take a function pointer and call it back, for example the comparator of `qsort` or a logging callback.
To give native code a pointer to a Java method, declare a `static native` method that takes an `Arena`,
returns `MemorySegment` and carries the `@Upcall` annotation with the name of a `static` method of the same class.

```java
@Upcall("compareInts")
private static native MemorySegment compareIntsStub(Arena arena);

private static int compareInts(MemorySegment a, MemorySegment b) {
    return Integer.compare(a.reinterpret(4).get(JAVA_INT, 0), b.reinterpret(4).get(JAVA_INT, 0));
}
```

Each call returns a new function pointer, valid while the arena is alive.
The parameters and the return value of the target follow the same rules as for `@Link`, including `@As`.
A `String` parameter receives a copy of the native string.
If the target throws, the exception goes to the uncaught exception handler of the thread,
and the function returns zero to native code instead of terminating the JVM.

### `Errno` support

SmallRye FFM includes an enumeration called `Errno` which can be used as an integer argument or return type.
Because it is a Java `enum`, `Errno` values can be used in `switch` statements.

Since most standard C or POSIX functions do not return `Errno` directly, there is also an `ErrnoConsumer`
interface which can provided as an argument to the `native` method.
The consumer will be populated with the `Errno` constant after the method is called.
Note that many APIs do not specify whether the `Errno` value is sensible if the operation succeeded,
so care should be taken to check the result of the function before using the error value
if the function has a separate success indicator.

```java
// example of handling errno
@Link
private static native double log(double value, ErrnoConsumer handler);

public static double log(double value) throws ArithmeticException {
    var errnoHolder = new ErrnoConsumer() {
        Errno errno;

        public void accept(Errno errno) {
            this.errno = errno;
        }
    };
    double result = log(value, errnoHolder);
    if (errnoHolder.errno != Errno.SUCCESS) {
        throw new ArithmeticException(errnoHolder.errno.message());
    }
    return result;
}
```

