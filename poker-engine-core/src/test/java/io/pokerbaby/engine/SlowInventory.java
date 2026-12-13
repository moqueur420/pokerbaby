package io.pokerbaby.engine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/** Independent discovery, without Gradle's --tests filter. */
public final class SlowInventory {
    private SlowInventory() {}

    public static void main(String[] args) throws Exception {
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClasspathRoots(Set.of(Path.of(args[0]))))
                .filters(TagFilter.includeTags("slow")).build();
        var plan = LauncherFactory.create().discover(request);
        var names = plan.getRoots().stream().flatMap(root -> plan.getDescendants(root).stream())
                .filter(test -> test.isTest()).map(test -> {
                    var method = (MethodSource) test.getSource().orElseThrow();
                    return method.getClassName() + "\t" + test.getDisplayName();
                }).sorted().toList();
        Files.write(Path.of(args[1]), names);
    }
}
