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

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import io.prometheus.client.Collector;
import io.prometheus.client.Collector.MetricFamilySamples;
import io.prometheus.client.Collector.MetricFamilySamples.Sample;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Preserves the public exporter's Dropwizard naming, metric types, and timer units. */
final class PrometheusSink implements MetricSource.Sink {
    private static final Logger LOG = LoggerFactory.getLogger(PrometheusSink.class);
    private static final WarningLimiter GAUGE_WARNINGS = new WarningLimiter();
    private static final List<Double> QUANTILES = List.of(0.5, 0.75, 0.95, 0.98, 0.99, 0.999);
    private final String prefix;
    private MetricFamilySamples family;

    PrometheusSink(String registryName) {
        this.prefix = registryName + "_";
    }

    MetricFamilySamples family() {
        return family;
    }

    /** {@inheritDoc} */
    @Override
    public boolean needsRates() {
        return false;
    }

    /** {@inheritDoc} */
    @Override
    public void gauge(String name, String type, Callable<?> value) {
        Object reading;
        try {
            reading = value.call();
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String safeName = Collector.sanitizeMetricName(prefix + name);
            if (GAUGE_WARNINGS.tryAcquire(System.nanoTime())) {
                LOG.warn("Unable to read gauge {} (repeat failures logged at debug)", safeName, e);
            } else {
                LOG.debug("Unable to read gauge {}", safeName, e);
            }
            return;
        }
        if (reading instanceof Number number) {
            addScalar(name, type, "", Collector.Type.GAUGE, number.doubleValue());
        } else if (reading instanceof Boolean state) {
            addScalar(name, type, "", Collector.Type.GAUGE, state ? 1 : 0);
        }
    }

    /** {@inheritDoc} */
    @Override
    public void counter(String name, String type, long count) {
        addScalar(name, type, "", Collector.Type.GAUGE, count);
    }

    /** {@inheritDoc} */
    @Override
    public void meter(String name, String type, long count, Optional<MetricSource.Rates> rates) {
        addScalar(name, type, "_total", Collector.Type.COUNTER, count);
    }

    /** {@inheritDoc} */
    @Override
    public void histogram(String name, String type, long count, MetricSource.Distribution distribution) {
        addSummary(name, type, count, distribution, 1);
    }

    /** {@inheritDoc} */
    @Override
    public void timer(String name, String type, long count, Optional<MetricSource.Rates> rates,
            MetricSource.Distribution distribution, TimeUnit unit) {
        addSummary(name, type, count, distribution, unit.toNanos(1) / Collector.NANOSECONDS_PER_SECOND);
    }

    private void addScalar(String name, String metricType, String suffix, Collector.Type type, double value) {
        String qualified = prefix + name;
        String sample = Collector.sanitizeMetricName(qualified + suffix);
        family = new MetricFamilySamples(sample, type, help(qualified, metricType),
                List.of(new Sample(sample, List.of(), List.of(), value)));
    }

    private void addSummary(String name, String type, long count, MetricSource.Distribution distribution, double scale) {
        String qualified = prefix + name;
        String qualifiedName = Collector.sanitizeMetricName(qualified);
        List<Sample> samples = new ArrayList<>();
        for (double fraction : QUANTILES) {
            distribution.quantile(fraction).ifPresent(value -> samples.add(
                    new Sample(qualifiedName, List.of("quantile"), List.of(Double.toString(fraction)), value * scale)));
        }
        samples.add(new Sample(qualifiedName + "_count", List.of(), List.of(), count));
        family = new MetricFamilySamples(qualifiedName, Collector.Type.SUMMARY, help(qualified, type), samples);
    }

    private static String help(String rawName, String type) {
        return "Generated from Dropwizard metric import (metric=" + rawName + ", type=" + type + ")";
    }
}
