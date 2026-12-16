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

import java.util.Hashtable;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

import com.codahale.metrics.MetricRegistry;
import io.prometheus.client.Collector.MetricFamilySamples;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.apache.sling.commons.metrics.reporting.MetricsView;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.InvalidSyntaxException;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.util.tracker.ServiceTracker;
import org.osgi.util.tracker.ServiceTrackerCustomizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Publishes Metrics 4 registries for both the Sling Web Console and Prometheus. */
@Component(service = BiConsumer.class, immediate = true, property = "sling.metrics.prometheus.view:Boolean=true")
public final class Metrics4Bridge
        implements BiConsumer<Map<Long, String>, BiPredicate<String, Supplier<MetricFamilySamples>>> {
    private static final Logger LOG = LoggerFactory.getLogger(Metrics4Bridge.class);
    private final WarningLimiter wiringChecks = new WarningLimiter();
    private final BundleContext context;
    private final ServiceTracker<MetricRegistry, ServiceRegistration<MetricSource>> tracker;
    private final MetricsView view;

    /**
     * Tracks registries from this bundle's Metrics 4 class space.
     * @param context this component's bundle context
     * @param view shared reporting service that ranks adapter metrics
     */
    @Activate
    public Metrics4Bridge(BundleContext context, @Reference MetricsView view) {
        if (context == null || view == null) {
            throw new IllegalArgumentException("Bundle context and metrics view are required for Metrics 4 reporting");
        }
        this.context = context;
        this.view = view;
        tracker = new ServiceTracker<>(context, MetricRegistry.class, new RegistryServices(context));
        try {
            tracker.open();
        } catch (RuntimeException | LinkageError failure) {
            try {
                tracker.close();
            } catch (RuntimeException | LinkageError cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    @Deactivate
    void deactivate() {
        tracker.close();
    }

    /** {@inheritDoc} */
    @Override
    public void accept(Map<Long, String> nativePrefixes, BiPredicate<String, Supplier<MetricFamilySamples>> publish) {
        if (nativePrefixes == null || publish == null) {
            throw new IllegalArgumentException("Native registry names and Prometheus family predicate are required");
        }
        view.collect(new MetricsView.Reader() {
            @Override
            public boolean needsRates() {
                return false;
            }

            @Override
            public boolean accept(String registry, ServiceReference<?> source, String name, MetricSource reading) {
                Object original = source.getProperty(MetricSource.ORIGINAL_SERVICE_ID);
                Object serviceId = original instanceof Long ? original : source.getProperty(Constants.SERVICE_ID);
                String nativePrefix = nativePrefixes.get(serviceId);
                if (nativePrefix == null && registry.isEmpty()) {
                    LOG.debug("No legacy Prometheus name for unnamed native registry {}", serviceId);
                    return false;
                }
                String prefix = nativePrefix != null ? nativePrefix : registry;
                String nativeName = nativePrefix != null && !(original instanceof Long) ? nativePrefix + "_" + name : null;
                return publish.test(nativeName, () -> render(prefix, reading));
            }
        });
        if (!nativePrefixes.isEmpty() && wiringChecks.tryAcquire(System.nanoTime())) {
            warnIfNativeClassSpacesDiffer(nativePrefixes);
        }
    }

    private void warnIfNativeClassSpacesDiffer(Map<Long, String> nativePrefixes) {
        Bundle provider = FrameworkUtil.getBundle(view.getClass());
        if (provider == null) {
            return;
        }
        String registryType = MetricRegistry.class.getName();
        ServiceReference<?>[] registries;
        try {
            registries = context.getAllServiceReferences(registryType, null);
        } catch (InvalidSyntaxException | IllegalStateException | SecurityException e) {
            LOG.debug("Unable to check Prometheus Metrics 3 registry wiring", e);
            return;
        }
        if (registries != null) {
            for (ServiceReference<?> registry : registries) {
                Object id = registry.getProperty(Constants.SERVICE_ID);
                if (nativePrefixes.containsKey(id) && !registry.isAssignableTo(provider, registryType)) {
                    LOG.warn("Prometheus Metrics 3 registry service {} is not visible to the Sling metrics view; "
                            + "wire the exporter and Sling Commons Metrics to the same Metrics 3 bundle", id);
                    return;
                }
            }
        }
    }

    private static MetricFamilySamples render(String prefix, MetricSource reading) {
        PrometheusSink sink = new PrometheusSink(prefix);
        reading.collect(sink);
        return sink.family();
    }

    private static Hashtable<String, Object> metadata(ServiceReference<MetricRegistry> reference) {
        Hashtable<String, Object> properties = new Hashtable<>();
        Object serviceId = reference.getProperty(Constants.SERVICE_ID);
        Object name = reference.getProperty(MetricSource.NAME);
        properties.put(MetricSource.NAME,
                name instanceof String logicalName && !logicalName.isBlank() ? logicalName : "registry-" + serviceId);
        properties.put(MetricSource.ORIGINAL_SERVICE_ID, serviceId);
        properties.put(MetricSource.PRIORITY, 4);
        Object ranking = reference.getProperty(Constants.SERVICE_RANKING);
        if (ranking instanceof Integer) {
            properties.put(Constants.SERVICE_RANKING, ranking);
        }
        return properties;
    }

    private static final class RegistryServices
            implements ServiceTrackerCustomizer<MetricRegistry, ServiceRegistration<MetricSource>> {
        private final BundleContext context;

        private RegistryServices(BundleContext context) {
            this.context = context;
        }

        @Override
        public ServiceRegistration<MetricSource> addingService(ServiceReference<MetricRegistry> reference) {
            MetricRegistry registry = context.getService(reference);
            if (registry == null) {
                return null;
            }
            try {
                RegistrySource source = new RegistrySource(registry);
                Hashtable<String, Object> properties = metadata(reference);
                return context.registerService(MetricSource.class, source, properties);
            } catch (RuntimeException | LinkageError e) {
                context.ungetService(reference);
                throw e;
            }
        }

        @Override
        public void modifiedService(
                ServiceReference<MetricRegistry> reference, ServiceRegistration<MetricSource> registration) {
            Hashtable<String, Object> properties;
            do {
                properties = metadata(reference);
                registration.setProperties(properties);
                // A concurrent notification can publish newer metadata while this one is in flight.
            } while (!properties.equals(metadata(reference)));
        }

        @Override
        public void removedService(
                ServiceReference<MetricRegistry> reference, ServiceRegistration<MetricSource> registration) {
            try {
                registration.unregister();
            } finally {
                context.ungetService(reference);
            }
        }
    }

}
