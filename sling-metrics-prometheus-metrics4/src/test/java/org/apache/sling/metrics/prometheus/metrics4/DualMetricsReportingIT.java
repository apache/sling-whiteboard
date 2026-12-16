/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.sling.metrics.prometheus.metrics4;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Hashtable;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.codahale.metrics.MetricRegistry;
import io.prometheus.client.Collector;
import io.prometheus.client.dropwizard.DropwizardExports;
import io.prometheus.client.exporter.MetricsServlet;
import io.prometheus.client.exporter.common.TextFormat;
import io.prometheus.client.hotspot.DefaultExports;
import org.apache.commons.io.output.WriterOutputStream;
import org.apache.commons.lang3.StringUtils;
import org.apache.felix.framework.FrameworkFactory;
import org.apache.felix.inventory.Format;
import org.apache.felix.inventory.InventoryPrinter;
import org.apache.felix.scr.component.ExtComponentContext;
import org.apache.felix.utils.json.JSONParser;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.framework.launch.Framework;
import org.osgi.service.component.ComponentContext;
import org.osgi.util.function.Function;
import org.osgi.util.promise.Promise;

/** Repeats the live A/B comparison with real OSGi bundle wiring and deterministic producers. */
public class DualMetricsReportingIT {
    private static final String REGISTRY_CLASS = "com.codahale.metrics.MetricRegistry";

    @Rule
    public final TemporaryFolder storage = new TemporaryFolder();

    @Test
    public void preservesMetrics3AndAddsMetrics4InBothReaders() throws Exception {
        Framework framework = newFramework();
        framework.start();
        try {
            BundleContext context = framework.getBundleContext();
            install(context, bundlePath("commons.slf4j.bundle"));
            Bundle metrics3 = install(context, bundlePath("metrics3.bundle"));
            installDependencies(context);
            Bundle metrics4 = install(context,
                    MetricRegistry.class.getProtectionDomain().getCodeSource().getLocation().toExternalForm());
            Bundle sling = install(context,
                    MetricSource.class.getProtectionDomain().getCodeSource().getLocation().toExternalForm());
            Bundle exporter = install(context, bundlePath("exporter.bundle"));
            Class<?> type3 = metrics3.loadClass(REGISTRY_CLASS);
            Class<?> type4 = metrics4.loadClass(REGISTRY_CLASS);
            Assert.assertNotSame(type3, type4);
            Assert.assertSame(type3, sling.loadClass(REGISTRY_CLASS));
            Assert.assertSame(type3, exporter.loadClass(REGISTRY_CLASS));

            var slingRegistry = awaitReference(context, REGISTRY_CLASS, "(name=sling)");
            Assert.assertSame(sling, slingRegistry.getBundle());
            Object slingMetrics = context.getService(slingRegistry);
            try {
                populate(slingMetrics, 11);
            } finally {
                context.ungetService(slingRegistry);
            }
            registerProducer(metrics3, "other", 17);
            Object unnamed = type3.getConstructor().newInstance();
            populate(unnamed, 29);
            metrics3.getBundleContext().registerService(REGISTRY_CLASS, unnamed, null);
            registerProducer(metrics4, "oak", 84);

            javax.servlet.Servlet prometheus = awaitService(
                    context, javax.servlet.Servlet.class, "(osgi.http.whiteboard.servlet.pattern=/metrics)");
            jakarta.servlet.Servlet console = awaitService(context, jakarta.servlet.Servlet.class,
                    "(felix.webconsole.label=slingmetrics)");
            InventoryPrinter inventory =
                    awaitService(context, InventoryPrinter.class, "(felix.inventory.printer.name=slingmetrics)");
            prometheus.init(Mockito.mock(javax.servlet.ServletConfig.class));
            try {
                awaitScrape(prometheus, "both Metrics 3 producers",
                        data -> data.containsKey("sling_operations") && data.containsKey("other_operations"));
                String initialExposition = scrape(prometheus);
                Map<String, Double> baseline = samples(initialExposition);
                Assert.assertEquals(11.0, baseline.get("sling_operations"), 0);
                Assert.assertEquals(17.0, baseline.get("other_operations"), 0);
                String unnamedCounter = Collector.sanitizeMetricName(unnamed + "_operations");
                Assert.assertEquals(29.0, baseline.get(unnamedCounter), 0);
                Assert.assertTrue(baseline.keySet().stream().anyMatch(name -> name.startsWith("jvm_")));
                assertAbsentOak(baseline, render(console), print(inventory, Format.JSON), print(inventory, Format.TEXT));

                Bundle adapter = install(context, bundlePath("adapter.bundle"));
                Assert.assertSame(type4, adapter.loadClass(REGISTRY_CLASS));
                var oakSource = awaitReference(context, MetricSource.class.getName(), "(name=oak)");
                var oakRegistry = awaitReference(context, REGISTRY_CLASS, "(name=oak)");
                Assert.assertEquals(oakRegistry.getProperty(Constants.SERVICE_ID),
                        oakSource.getProperty(MetricSource.ORIGINAL_SERVICE_ID));

                awaitScrape(prometheus, "Metrics 4 Oak", data -> data.containsKey("oak_operations"));
                String exposition = scrape(prometheus);
                Map<String, Double> mixed = samples(exposition);
                Assert.assertTrue(mixed.keySet().containsAll(baseline.keySet()));
                Assert.assertEquals(29.0, mixed.get(unnamedCounter), 0);
                Assert.assertEquals(existingTypes(initialExposition), existingTypes(exposition));
                Assert.assertEquals(initialExposition.lines().filter(line -> line.startsWith("# HELP sling_")).sorted().toList(),
                        exposition.lines().filter(line -> line.startsWith("# HELP sling_")).sorted().toList());
                baseline.forEach((name, value) -> {
                    if (name.startsWith("sling_") || name.startsWith("other_")) {
                        Assert.assertEquals(name, value, mixed.get(name));
                    }
                });
                Assert.assertTrue(exposition.contains("# TYPE oak_document_find summary"));
                Assert.assertTrue(exposition.contains("# TYPE oak_operations gauge"));
                Assert.assertTrue(exposition.contains("# TYPE oak_events_total counter"));
                Assert.assertEquals(84.0, mixed.get("oak_operations"), 0);
                Assert.assertEquals(1.0, mixed.get("oak_ready"), 0);
                Assert.assertEquals(3.0, mixed.get("oak_events_total"), 0);
                Assert.assertEquals(9.0, quantile(mixed, "oak_size"), 0);
                Assert.assertEquals(0.25, quantile(mixed, "oak_document_find"), 0.000001);
                Assert.assertEquals(2.0, mixed.get("oak_document_find_count"), 0);
                Assert.assertEquals(registryExposition(initialExposition, "sling_", "producer_"),
                        registryExposition(exposition, "oak_", "producer_"));

                String html = render(console);
                String text = print(inventory, Format.TEXT);
                for (String view : List.of(html, text)) {
                    Assert.assertTrue(view.contains("sling:document_find"));
                    Assert.assertTrue(view.contains("other:document_find"));
                    Assert.assertTrue(view.contains("oak:document_find"));
                }
                Map<String, Object> json = new JSONParser(print(inventory, Format.JSON)).getParsed();
                Map<?, ?> timers = (Map<?, ?>) json.get("timers");
                Assert.assertTrue(timers.keySet().containsAll(
                        List.of("sling:document_find", "other:document_find", "oak:document_find")));
                Map<?, ?> timer = (Map<?, ?>) timers.get("oak:document_find");
                Assert.assertEquals(
                        mixed.get("oak_document_find_count"), ((Number) timer.get("count")).doubleValue(), 0);
                Assert.assertEquals("milliseconds", timer.get("duration_units"));
                Assert.assertEquals(250.0, ((Number) timer.get("p50")).doubleValue(), 0);

                Object legacyRegistry = type3.getConstructor().newInstance();
                AtomicInteger legacyGaugeReads = new AtomicInteger();
                registerGauge(legacyRegistry, "ready", legacyGaugeReads::incrementAndGet);
                registerGauge(legacyRegistry, "fallback_ready", () -> 23);
                for (var entry : Map.of("operations", 7L, "legacy_only", 23L, "document_find_count", 31L).entrySet()) {
                    Object counter = type3.getMethod("counter", String.class).invoke(legacyRegistry, entry.getKey());
                    counter.getClass().getMethod("inc", long.class).invoke(counter, entry.getValue());
                }
                ServiceRegistration<?> legacyOak = metrics3.getBundleContext().registerService(
                        REGISTRY_CLASS, legacyRegistry, new Hashtable<>(Map.of("name", "oak")));
                Map<String, Double> withLegacyOak =
                        awaitScrape(prometheus, "legacy Oak metrics", data -> data.containsKey("oak_legacy_only"));
                Assert.assertEquals(23.0, withLegacyOak.get("oak_legacy_only"), 0);
                Assert.assertEquals(0, legacyGaugeReads.get());
                Assert.assertEquals(31.0, withLegacyOak.get("oak_document_find_count"), 0);
                Assert.assertFalse(withLegacyOak.containsKey("oak_document_find{quantile=\"0.5\"}"));

                AtomicBoolean failPreferredGauge = new AtomicBoolean(true);
                Object preferredRegistry = context.getService(oakRegistry);
                try {
                    registerGauge(preferredRegistry, "fallback_ready", () -> {
                        if (failPreferredGauge.get()) {
                            throw new IllegalStateException("Preferred gauge unavailable");
                        }
                        return 42;
                    });
                    Map<String, Double> withFailedGauge = samples(scrape(prometheus));
                    Assert.assertEquals(Double.valueOf(23), withFailedGauge.get("oak_fallback_ready"));
                    Assert.assertEquals(Double.valueOf(84), withFailedGauge.get("oak_operations"));

                    failPreferredGauge.set(false);
                    Map<String, Double> withRecoveredGauge = samples(scrape(prometheus));
                    Assert.assertEquals(Double.valueOf(42), withRecoveredGauge.get("oak_fallback_ready"));
                    Assert.assertEquals(Double.valueOf(84), withRecoveredGauge.get("oak_operations"));
                } finally {
                    context.ungetService(oakRegistry);
                }

                Object fallback = type4.getConstructor().newInstance();
                Object fallbackCounter = type4.getMethod("counter", String.class).invoke(fallback, "document_find");
                fallbackCounter.getClass().getMethod("inc", long.class).invoke(fallbackCounter, 19L);
                ServiceRegistration<?> fallbackOak = metrics4.getBundleContext().registerService(
                        REGISTRY_CLASS, fallback, new Hashtable<>(Map.of("name", "oak", Constants.SERVICE_RANKING, -1)));
                Map<String, Double> withFallback = awaitScrape(prometheus, "renderable alternate Oak reading",
                        data -> Double.valueOf(19).equals(data.get("oak_document_find")));
                Assert.assertEquals(31.0, withFallback.get("oak_document_find_count"), 0);
                fallbackOak.unregister();
                Assert.assertEquals(23, inventoryCount(inventory, "oak:legacy_only"));
                Assert.assertEquals(84.0, samples(scrape(prometheus)).get("oak_operations"), 0);
                Assert.assertEquals(84, inventoryCount(inventory, "oak:operations"));
                adapter.stop();
                awaitScrape(
                        prometheus, "legacy Oak fallback", data -> Double.valueOf(7).equals(data.get("oak_operations")));
                Assert.assertTrue(legacyGaugeReads.get() > 0);
                Assert.assertEquals(29.0, samples(scrape(prometheus)).get(unnamedCounter), 0);
                Assert.assertEquals(7, inventoryCount(inventory, "oak:operations"));
                legacyOak.unregister();
                assertAbsentOak(awaitScrape(prometheus, "legacy Oak removal", DualMetricsReportingIT::hasNoOak),
                        render(console),
                        print(inventory, Format.JSON), print(inventory, Format.TEXT));
                Assert.assertEquals(oakRegistry, awaitReference(context, REGISTRY_CLASS, "(name=oak)"));
                adapter.start();
                awaitScrape(prometheus, "restarted Metrics 4 companion",
                        data -> Double.valueOf(84).equals(data.get("oak_operations")));
            } finally {
                prometheus.destroy();
            }
        } finally {
            framework.stop();
            framework.waitForStop(TimeUnit.SECONDS.toMillis(10));
        }
    }

    /** An already-resolved standalone exporter can remain wired to Metrics 3.1. */
    @Test
    public void detectsSplitMetrics3ClassSpaces() throws Exception {
        Framework framework = newFramework();
        ByteArrayOutputStream logs = new ByteArrayOutputStream();
        PrintStream previousOutput = System.out;
        try (PrintStream capture = new PrintStream(logs, true, StandardCharsets.UTF_8)) {
            System.setOut(capture);
            framework.start();
            BundleContext context = framework.getBundleContext();
            install(context, bundlePath("commons.slf4j.bundle"));
            Bundle metrics31 = install(context, bundlePath("metrics31.bundle"));
            installDependencies(context);
            Bundle exporter = install(context, bundlePath("exporter.bundle"));
            ServiceRegistration<?> legacy = registerProducer(metrics31, "legacy", 17);
            Bundle metrics32 = install(context, bundlePath("metrics3.bundle"));
            Bundle sling = install(context,
                    MetricSource.class.getProtectionDomain().getCodeSource().getLocation().toExternalForm());
            Assert.assertSame(metrics31.loadClass(REGISTRY_CLASS), exporter.loadClass(REGISTRY_CLASS));
            Assert.assertSame(metrics32.loadClass(REGISTRY_CLASS), sling.loadClass(REGISTRY_CLASS));
            Assert.assertFalse(legacy.getReference().isAssignableTo(sling, REGISTRY_CLASS));

            javax.servlet.Servlet prometheus = awaitService(
                    context, javax.servlet.Servlet.class, "(osgi.http.whiteboard.servlet.pattern=/metrics)");
            prometheus.init(Mockito.mock(javax.servlet.ServletConfig.class));
            try {
                awaitScrape(prometheus, "Metrics 3.1 standalone registry",
                        data -> Double.valueOf(17).equals(data.get("legacy_operations")));
                Bundle metrics4 = install(context,
                        MetricRegistry.class.getProtectionDomain().getCodeSource().getLocation().toExternalForm());
                registerProducer(metrics4, "oak", 84);
                install(context, bundlePath("adapter.bundle"));
                Map<String, Double> shared = awaitScrape(prometheus, "companion activation",
                        data -> Double.valueOf(84).equals(data.get("oak_operations")));
                Assert.assertFalse(shared.containsKey("legacy_operations"));
                Assert.assertTrue(logs.toString(StandardCharsets.UTF_8).contains("Metrics 3 registry service "
                        + legacy.getReference().getProperty(Constants.SERVICE_ID) + " is not visible to the Sling metrics view"));
            } finally {
                prometheus.destroy();
            }
        } finally {
            System.setOut(previousOutput);
            framework.stop();
            framework.waitForStop(TimeUnit.SECONDS.toMillis(10));
        }
    }

    private Framework newFramework() throws Exception {
        return new FrameworkFactory().newFramework(Map.of(
                Constants.FRAMEWORK_STORAGE, storage.newFolder().getAbsolutePath(),
                Constants.FRAMEWORK_SYSTEMPACKAGES_EXTRA,
                "javax.servlet;version=3.1,javax.servlet.http;version=3.1,"
                        + "jakarta.servlet;version=6.1,jakarta.servlet.http;version=6.1,"
                        + "org.apache.felix.inventory;version=1.0",
                Constants.FRAMEWORK_SYSTEMCAPABILITIES_EXTRA,
                "osgi.implementation;osgi.implementation=osgi.http;version:Version=1.1.0"));
    }

    private static void installDependencies(BundleContext context) throws Exception {
        for (Class<?> dependency : List.of(Function.class, Promise.class, ComponentContext.class,
                ExtComponentContext.class, StringUtils.class, WriterOutputStream.class, Collector.class,
                TextFormat.class, MetricsServlet.class, DropwizardExports.class, DefaultExports.class)) {
            install(context, dependency.getProtectionDomain().getCodeSource().getLocation().toExternalForm());
        }
    }

    private static ServiceRegistration<?> registerProducer(Bundle metrics, String name, long count) throws Exception {
        Class<?> type = metrics.loadClass(REGISTRY_CLASS);
        Object registry = type.getConstructor().newInstance();
        populate(registry, count);
        return metrics.getBundleContext().registerService(
                REGISTRY_CLASS, registry, new Hashtable<>(Map.of("name", name)));
    }

    private static void populate(Object registry, long count) throws Exception {
        Class<?> type = registry.getClass();
        Object counter = type.getMethod("counter", String.class).invoke(registry, "operations");
        counter.getClass().getMethod("inc", long.class).invoke(counter, count);
        Object timer = type.getMethod("timer", String.class).invoke(registry, "document_find");
        for (int i = 0; i < 2; i++) {
            timer.getClass().getMethod("update", long.class, TimeUnit.class).invoke(timer, 250L, TimeUnit.MILLISECONDS);
        }
        Object meter = type.getMethod("meter", String.class).invoke(registry, "events");
        meter.getClass().getMethod("mark", long.class).invoke(meter, 3L);
        Object histogram = type.getMethod("histogram", String.class).invoke(registry, "size");
        histogram.getClass().getMethod("update", long.class).invoke(histogram, 9L);
        registerGauge(registry, "ready", () -> true);
    }

    private static void registerGauge(Object registry, String name, Supplier<?> value) throws Exception {
        Class<?> type = registry.getClass();
        ClassLoader loader = type.getClassLoader();
        Class<?> gauge = loader.loadClass("com.codahale.metrics.Gauge");
        Object proxy = Proxy.newProxyInstance(loader, new Class<?>[] {gauge}, (instance, method, args) -> value.get());
        type.getMethod("register", String.class, loader.loadClass("com.codahale.metrics.Metric"))
                .invoke(registry, name, proxy);
    }

    private static Bundle install(BundleContext context, String location) throws Exception {
        Bundle bundle = context.installBundle(location);
        bundle.start();
        return bundle;
    }

    private static String bundlePath(String property) {
        return Path.of(System.getProperty(property)).toUri().toString();
    }

    private static ServiceReference<?> awaitReference(BundleContext context, String type, String filter)
            throws Exception {
        long start = System.nanoTime();
        do {
            ServiceReference<?>[] refs = context.getAllServiceReferences(type, filter);
            if (refs != null && refs.length == 1) {
                return refs[0];
            }
            Thread.sleep(25);
        } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
        throw new AssertionError("Expected one OSGi service: " + type + " " + filter);
    }

    private static <T> T awaitService(BundleContext context, Class<T> type, String filter) throws Exception {
        T service = type.cast(context.getService(awaitReference(context, type.getName(), filter)));
        Assert.assertNotNull(service);
        return service;
    }

    private static String scrape(javax.servlet.Servlet servlet) throws Exception {
        var request = Mockito.mock(javax.servlet.http.HttpServletRequest.class);
        var response = Mockito.mock(javax.servlet.http.HttpServletResponse.class);
        StringWriter text = new StringWriter();
        Mockito.when(request.getMethod()).thenReturn("GET");
        Mockito.when(request.getRequestURI()).thenReturn("/metrics");
        Mockito.when(response.getWriter()).thenReturn(new PrintWriter(text));
        servlet.service(request, response);
        return text.toString();
    }

    private static Map<String, Double> awaitScrape(
            javax.servlet.Servlet servlet, String expectation, Predicate<Map<String, Double>> matches) throws Exception {
        long start = System.nanoTime();
        Map<String, Double> last;
        do {
            last = samples(scrape(servlet));
            if (matches.test(last)) {
                return last;
            }
            Thread.sleep(25);
        } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
        throw new AssertionError("Expected " + expectation + "; observed " + last.keySet());
    }

    private static String render(jakarta.servlet.Servlet servlet) throws Exception {
        var request = Mockito.mock(jakarta.servlet.http.HttpServletRequest.class);
        var response = Mockito.mock(jakarta.servlet.http.HttpServletResponse.class);
        StringWriter text = new StringWriter();
        Mockito.when(request.getMethod()).thenReturn("GET");
        Mockito.when(request.getRequestURI()).thenReturn("/system/console/slingmetrics");
        Mockito.when(response.getWriter()).thenReturn(new PrintWriter(text));
        servlet.service(request, response);
        return text.toString();
    }

    private static String print(InventoryPrinter inventory, Format format) {
        StringWriter text = new StringWriter();
        inventory.print(new PrintWriter(text), format, false);
        return text.toString();
    }

    private static long inventoryCount(InventoryPrinter inventory, String name) throws Exception {
        Map<?, ?> counters = (Map<?, ?>) new JSONParser(print(inventory, Format.JSON)).getParsed().get("counters");
        return ((Number) ((Map<?, ?>) counters.get(name)).get("count")).longValue();
    }

    private static List<String> registryExposition(String body, String prefix, String normalizedPrefix) {
        return body.lines()
                .filter(line -> line.startsWith(prefix) || line.startsWith("# HELP " + prefix)
                        || line.startsWith("# TYPE " + prefix))
                .filter(line -> !line.startsWith(prefix + "operations "))
                .filter(line -> !line.startsWith("# HELP " + prefix + "ready "))
                .map(line -> line.replace(prefix, normalizedPrefix))
                .sorted()
                .toList();
    }

    private static List<String> existingTypes(String body) {
        return body.lines().filter(line -> line.startsWith("# TYPE sling_") || line.startsWith("# TYPE other_"))
                .sorted().toList();
    }

    private static Map<String, Double> samples(String body) {
        Map<String, Double> result = new LinkedHashMap<>();
        body.lines().filter(line -> !line.isBlank() && !line.startsWith("#")).forEach(line -> {
            int space = line.lastIndexOf(' ');
            String nameAndLabels = line.substring(0, space);
            String value = line.substring(space + 1);
            double number = switch (value) {
                case "+Inf" -> Double.POSITIVE_INFINITY;
                case "-Inf" -> Double.NEGATIVE_INFINITY;
                default -> Double.parseDouble(value);
            };
            Assert.assertNull("Duplicate sample " + nameAndLabels, result.putIfAbsent(nameAndLabels, number));
        });
        return result;
    }

    private static double quantile(Map<String, Double> samples, String family) {
        return samples.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(family + "{quantile=\"0.5\""))
                .mapToDouble(Map.Entry::getValue)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No median for " + family));
    }

    private static void assertAbsentOak(Map<String, Double> samples, String... consoleViews) {
        Assert.assertTrue(hasNoOak(samples));
        for (String view : consoleViews) {
            Assert.assertTrue(view.contains("sling:document_find"));
            Assert.assertTrue(view.contains("other:document_find"));
            Assert.assertFalse(view.contains("oak:document_find"));
        }
    }

    private static boolean hasNoOak(Map<String, Double> data) {
        return data.keySet().stream().noneMatch(name -> name.startsWith("oak_"));
    }
}
