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

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import org.junit.Assert;
import org.junit.Test;

/** Tests failure isolation and scalar conversion in {@link PrometheusSink}. */
public class PrometheusSinkTest {
    /** The warning limiter admits a new diagnostic only after the suppression interval. */
    @Test
    public void suppressesRepeatWarningsUntilTheNextInterval() {
        WarningLimiter warnings = new WarningLimiter();
        long minute = TimeUnit.MINUTES.toNanos(1);
        Assert.assertTrue(warnings.tryAcquire(0));
        Assert.assertFalse(warnings.tryAcquire(minute - 1));
        Assert.assertTrue(warnings.tryAcquire(minute));
        Assert.assertFalse(warnings.tryAcquire(minute));
    }

    /** A failed or unsupported gauge must not hide valid numeric and boolean series. */
    @Test
    public void keepsHealthySamplesWhenAGaugeFailsOrCannotBeRepresented() {
        PrometheusSink failing = new PrometheusSink("oak");
        failing.gauge("failing", "Gauge", () -> {
            throw new IOException("Gauge unavailable");
        });
        PrometheusSink text = new PrometheusSink("oak");
        text.gauge("text", "Gauge", () -> "unrepresentable");
        PrometheusSink ready = new PrometheusSink("oak");
        ready.gauge("ready", "Gauge", () -> 12.5);
        PrometheusSink enabled = new PrometheusSink("oak");
        enabled.gauge("enabled", "Gauge", () -> false);

        Assert.assertNull(failing.family());
        Assert.assertNull(text.family());
        Assert.assertEquals("oak_ready", ready.family().name);
        Assert.assertEquals(12.5, ready.family().samples.get(0).value, 0);
        Assert.assertEquals(0.0, enabled.family().samples.get(0).value, 0);
    }

    /** A cancelled gauge preserves interruption without emitting a sample. */
    @Test
    public void preservesInterruptionWhenAGaugeIsCancelled() {
        PrometheusSink sink = new PrometheusSink("oak");
        try {
            sink.gauge("cancelled", "Gauge", () -> {
                throw new InterruptedException("Gauge interrupted");
            });
            Assert.assertTrue(Thread.currentThread().isInterrupted());
            Assert.assertNull(sink.family());
        } finally {
            Thread.interrupted();
        }
    }
}
