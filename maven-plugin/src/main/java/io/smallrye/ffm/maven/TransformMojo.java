package io.smallrye.ffm.maven;

import java.io.File;
import java.util.List;

import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

/**
 * The transform Mojo.
 */
@Mojo(name = "transform", defaultPhase = LifecyclePhase.PROCESS_CLASSES, threadSafe = true, requiresDependencyResolution = ResolutionScope.COMPILE)
public final class TransformMojo extends AbstractTransformMojo {
    /**
     * The directory holding the project classes.
     */
    @Parameter(defaultValue = "${project.build.outputDirectory}", required = true, property = "smallrye-ffm.classesDirectory")
    private File classesDirectory;

    /**
     * The compile classpath elements used to resolve referenced structures and enums.
     */
    @Parameter(defaultValue = "${project.compileClasspathElements}", readonly = true)
    private List<String> classpathElements;

    /**
     * Construct a new instance.
     */
    public TransformMojo() {
    }

    File classesDirectory() {
        return classesDirectory;
    }

    @Override
    List<String> classpathElements() {
        return classpathElements;
    }
}
