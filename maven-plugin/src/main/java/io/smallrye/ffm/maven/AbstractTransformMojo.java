package io.smallrye.ffm.maven;

import java.io.File;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Parameter;

import io.smallrye.simple_ir.SimpleIR;

/**
 * The base class for transformation mojos.
 */
public abstract class AbstractTransformMojo extends AbstractMojo {
    /**
     * Skip the transformation.
     */
    @Parameter(defaultValue = "false", property = "smallrye.ffm.skip")
    private boolean skip;

    /**
     * Optional external layout YAML configuration file, in addition to any
     * {@code META-INF/smallrye-ffm/layouts.yaml} resources found on the classpath.
     */
    @Parameter(property = "smallrye.ffm.layoutsFile")
    private File layoutsFile;

    /**
     * The project group ID, used in the path of the generated GraalVM native metadata.
     */
    @Parameter(defaultValue = "${project.groupId}", readonly = true)
    private String groupId;

    /**
     * The project artifact ID, used in the path of the generated GraalVM native metadata.
     */
    @Parameter(defaultValue = "${project.artifactId}", readonly = true)
    private String artifactId;

    /**
     * Write GraalVM native metadata which registers the downcalls linked by the transformed classes.
     * The file is {@code META-INF/native-image/<groupId>/<artifactId>/smallrye-ffm/reachability-metadata.json}
     * in the classes directory; native-image reads it along with every other metadata file on the class path.
     * This is off by default.
     */
    @Parameter(defaultValue = "false", property = "smallrye.ffm.generateGraalVMNativeMetadata")
    private boolean generateGraalVMNativeMetadata;

    /**
     * Construct a new instance.
     */
    AbstractTransformMojo() {
    }

    public void execute() throws MojoExecutionException, MojoFailureException {
        if (skip || skipped()) {
            getLog().info("Skipping the transformation");
            return;
        }
        Path classes = classesDirectory().toPath();
        if (!Files.isDirectory(classes)) {
            getLog().info("Nothing to transform: " + classes + " does not exist");
            return;
        }
        getLog().info("Transforming classes in path: " + classes);
        GraalVMNativeMetadata metadata = new GraalVMNativeMetadata();
        int cnt;
        try (ClassPathIndex index = ClassPathIndex.open(classes, classpathElements())) {
            ClassFile cf = ClassFile.of(
                    ClassFile.StackMapsOption.STACK_MAPS_WHEN_REQUIRED,
                    ClassFile.ClassHierarchyResolverOption.of(index));
            ExternalLayouts externalLayouts = ExternalLayouts.load(
                    layoutsFile != null ? layoutsFile.toPath() : null, index);
            StructRegistry registry = new StructRegistry(index, externalLayouts);

            List<Path> classFiles = new ArrayList<>();
            collectClassFiles(classes, classFiles);
            List<ParsedClass> parsedClasses = new ArrayList<>(classFiles.size());
            for (Path file : classFiles) {
                ClassModel cm = cf.parse(file);
                registry.register(cm);
                parsedClasses.add(new ParsedClass(file, cm));
            }
            registry.validateAll();
            SimpleIR ir = SimpleIR.create(index);
            cnt = transformClasses(cf, ir, registry, index, parsedClasses,
                    generateGraalVMNativeMetadata ? metadata : null);
        } catch (IllegalArgumentException e) {
            throw new MojoFailureException(e.getMessage(), e);
        } catch (IOException e) {
            throw new MojoFailureException("Failed to transform classes in " + classes + ": " + e.getMessage(), e);
        }
        if (generateGraalVMNativeMetadata) {
            Path file = classes.resolve("META-INF").resolve("native-image").resolve(groupId).resolve(artifactId)
                    .resolve("smallrye-ffm").resolve("reachability-metadata.json");
            try {
                metadata.write(file);
            } catch (GraalVMNativeMetadata.NotOursException e) {
                throw new MojoFailureException(e.getMessage(), e);
            } catch (IOException e) {
                throw new MojoFailureException("Failed to write " + file, e);
            }
            if (!metadata.downcalls().isEmpty()) {
                getLog().info(
                        "Registered " + metadata.downcalls().size() + " downcall shapes for GraalVM native image in " + file);
            }
        }
        switch (cnt) {
            case 0 -> getLog().info("No classes transformed");
            case 1 -> getLog().info("Transformed 1 class");
            default -> getLog().info("Transformed " + cnt + " classes");
        }
    }

    private static void collectClassFiles(Path dir, List<Path> classFiles) throws IOException {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path file : ds) {
                if (Files.isDirectory(file)) {
                    collectClassFiles(file, classFiles);
                } else if (file.getFileName().toString().endsWith(".class")) {
                    classFiles.add(file);
                }
            }
        }
    }

    private int transformClasses(ClassFile cf, SimpleIR ir, StructRegistry registry, ClassPathIndex index,
            List<ParsedClass> parsedClasses, GraalVMNativeMetadata metadata)
            throws MojoFailureException {
        int cnt = 0;
        for (ParsedClass pc : parsedClasses) {
            Path file = pc.file();
            ClassModel cm = pc.model();
            boolean isStruct = StructModel.isStructOrUnion(cm);
            var resHolder = new Object() {
                boolean res;
            };
            byte[] result;
            try {
                result = cf.transformClass(cm, (zb, ce) -> {
                    boolean changed = isStruct
                            ? Generator.processStructElement(zb, cm, ce)
                            : Generator.processElement(zb, cm, ce, ir, registry, index, getLog()::warn);
                    if (changed) {
                        resHolder.res = true;
                    }
                });
            } catch (IllegalArgumentException e) {
                throw new MojoFailureException("Failed to transform " + file + ": " + e.getMessage(), e);
            }
            if (resHolder.res) {
                cnt++;
                if (metadata != null) {
                    metadata.addClass(cf.parse(result));
                }
                try {
                    Files.write(file, result);
                } catch (IOException e) {
                    throw new MojoFailureException("Failed to write " + file, e);
                }
            } else if (metadata != null) {
                metadata.addClass(cm);
            }
        }
        return cnt;
    }

    abstract File classesDirectory();

    abstract List<String> classpathElements();

    /**
     * {@return {@code true} if the goal has its own reason to skip, beyond the {@code skip} parameter}
     */
    boolean skipped() {
        return false;
    }

    private record ParsedClass(Path file, ClassModel model) {
    }
}
