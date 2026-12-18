/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.sling.metrics.prometheus.metrics4;

import java.util.Hashtable;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.codahale.metrics.MetricRegistry;
import org.apache.felix.framework.FrameworkFactory;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceEvent;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.framework.launch.Framework;

/** Tests the adapter services published by {@link Metrics4RegistryTracker}. */
public class Metrics4RegistryTrackerTest {
    @Rule
    public final TemporaryFolder storage = new TemporaryFolder();

    /** A later producer rename remains visible after the first callback finishes. */
    @Test
    public void usesLatestPublishedNameAfterOverlappingNotifications() throws Exception {
        Framework framework = startFramework();
        try {
            BundleContext context = framework.getBundleContext();
            MetricRegistry registry = new MetricRegistry();
            registry.counter("operations").inc();
            ServiceRegistration<MetricRegistry> producer =
                    context.registerService(MetricRegistry.class, registry, named("initial"));
            Metrics4RegistryTracker bridge = new Metrics4RegistryTracker(context);
            CountDownLatch firstPublished = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            ExecutorService threads = Executors.newFixedThreadPool(2);
            try {
                context.addServiceListener(event -> {
                    if (event.getType() == ServiceEvent.MODIFIED
                            && "first".equals(event.getServiceReference().getProperty(MetricSource.NAME))) {
                        firstPublished.countDown();
                        awaitRelease(releaseFirst);
                    }
                }, "(objectClass=" + MetricSource.class.getName() + ")");
                Future<?> first = threads.submit(() -> producer.setProperties(named("first")));
                try {
                    Assert.assertTrue(firstPublished.await(5, TimeUnit.SECONDS));
                    threads.submit(() -> producer.setProperties(named("last"))).get(5, TimeUnit.SECONDS);
                } finally {
                    releaseFirst.countDown();
                }
                first.get(5, TimeUnit.SECONDS);
                ServiceReference<MetricSource> projected = context.getServiceReference(MetricSource.class);
                Assert.assertEquals("last", projected.getProperty(MetricSource.NAME));
            } finally {
                threads.shutdownNow();
                try {
                    Assert.assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS));
                } finally {
                    bridge.deactivate();
                }
            }
        } finally {
            framework.stop();
            framework.waitForStop(TimeUnit.SECONDS.toMillis(10));
        }
    }

    /** Publishes native preference metadata, including a stable name for an unnamed registry. */
    @Test
    public void publishesPreferenceMetadataAndRemovesWithdrawnSource() throws Exception {
        Framework framework = startFramework();
        try {
            BundleContext context = framework.getBundleContext();
            registerCounter(context, 3, named("oak"));
            Hashtable<String, Object> properties = named("oak");
            properties.put(Constants.SERVICE_RANKING, 10);
            ServiceRegistration<MetricRegistry> preferred = registerCounter(context, 7, properties);
            ServiceRegistration<MetricRegistry> unnamed = registerCounter(context, 11, named(" "));
            Object serviceId = unnamed.getReference().getProperty(Constants.SERVICE_ID);
            String fallbackName = "registry-" + serviceId;
            Metrics4RegistryTracker bridge = new Metrics4RegistryTracker(context);
            try {
                var preferredSource = context.getServiceReference(MetricSource.class);
                Assert.assertEquals(10, preferredSource.getProperty(Constants.SERVICE_RANKING));
                Assert.assertEquals(preferred.getReference().getProperty(Constants.SERVICE_ID),
                        preferredSource.getProperty(MetricSource.ORIGINAL_SERVICE_ID));
                Assert.assertEquals(1, context.getServiceReferences(MetricSource.class,
                        "(name=" + fallbackName + ")").size());
                preferred.unregister();
                Assert.assertEquals(1, context.getServiceReferences(MetricSource.class, "(name=oak)").size());
            } finally {
                bridge.deactivate();
            }
        } finally {
            framework.stop();
            framework.waitForStop(TimeUnit.SECONDS.toMillis(10));
        }
    }

    /** A failed activation withdraws sources published before the failure. */
    @Test
    public void closesTrackerAfterPartialActivation() throws Exception {
        Framework framework = startFramework();
        try {
            BundleContext context = framework.getBundleContext();
            registerCounter(context, 3, named("first"));
            registerCounter(context, 7, named("second"));
            BundleContext failing = Mockito.mock(BundleContext.class, AdditionalAnswers.delegatesTo(context));
            AtomicInteger registrations = new AtomicInteger();
            IllegalStateException failure = new IllegalStateException("test registration failure");
            Mockito.doAnswer(invocation -> {
                if (registrations.incrementAndGet() == 2) {
                    throw failure;
                }
                MetricSource source = invocation.getArgument(1);
                return context.registerService(MetricSource.class, source, invocation.getArgument(2));
            }).when(failing).registerService(Mockito.eq(MetricSource.class), Mockito.any(MetricSource.class),
                    Mockito.any());

            Assert.assertSame(failure, Assert.assertThrows(IllegalStateException.class,
                    () -> new Metrics4RegistryTracker(failing)));
            registerCounter(context, 11, named("later"));
            Assert.assertTrue(context.getServiceReferences(MetricSource.class, null).isEmpty());
        } finally {
            framework.stop();
            framework.waitForStop(TimeUnit.SECONDS.toMillis(10));
        }
    }

    private Framework startFramework() throws Exception {
        Framework framework = new FrameworkFactory().newFramework(Map.of(
                Constants.FRAMEWORK_STORAGE, storage.newFolder().getAbsolutePath(),
                Constants.FRAMEWORK_SYSTEMPACKAGES_EXTRA,
                "com.codahale.metrics,org.apache.sling.commons.metrics.reporting"));
        framework.start();
        return framework;
    }

    private static ServiceRegistration<MetricRegistry> registerCounter(
            BundleContext context, long count, Hashtable<String, Object> properties) {
        MetricRegistry registry = new MetricRegistry();
        registry.counter("operations").inc(count);
        return context.registerService(MetricRegistry.class, registry, properties);
    }

    private static Hashtable<String, Object> named(String name) {
        return new Hashtable<>(Map.of(MetricSource.NAME, name));
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting to release the first modification");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting for the first modification", e);
        }
    }
}
