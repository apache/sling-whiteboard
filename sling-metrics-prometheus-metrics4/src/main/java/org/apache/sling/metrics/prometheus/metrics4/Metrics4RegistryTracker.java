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

import com.codahale.metrics.MetricRegistry;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.util.tracker.ServiceTracker;
import org.osgi.util.tracker.ServiceTrackerCustomizer;

/** Publishes Metrics 4 registries as reporting sources. */
@Component(immediate = true)
public final class Metrics4RegistryTracker {
    private final ServiceTracker<MetricRegistry, ServiceRegistration<MetricSource>> tracker;

    /**
     * Tracks registries from this bundle's Metrics 4 class space.
     * @param context this component's bundle context
     * @throws IllegalArgumentException if the bundle context is null
     */
    @Activate
    public Metrics4RegistryTracker(BundleContext context) {
        if (context == null) {
            throw new IllegalArgumentException("Bundle context is required for Metrics 4 reporting");
        }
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

    private record RegistryServices(BundleContext context)
                implements ServiceTrackerCustomizer<MetricRegistry, ServiceRegistration<MetricSource>> {

        /**
         * {@inheritDoc}
         */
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

            /**
             * {@inheritDoc}
             */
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

            /**
             * {@inheritDoc}
             */
            @Override
            public void removedService(
                    ServiceReference<MetricRegistry> reference, ServiceRegistration<MetricSource> registration) {
                try {
                    registration.unregister();
                } finally {
                    context.ungetService(reference);
                }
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
        }

}
