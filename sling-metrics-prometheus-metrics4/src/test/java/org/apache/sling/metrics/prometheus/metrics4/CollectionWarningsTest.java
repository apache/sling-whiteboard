/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.sling.metrics.prometheus.metrics4;

import java.util.concurrent.TimeUnit;

import org.apache.sling.metrics.prometheus.metrics4.CollectionWarnings.Decision;
import org.junit.Assert;
import org.junit.Test;

/** Tests the adapter's logging policy in {@link CollectionWarnings}. */
public class CollectionWarningsTest {
    /** A failure does not consume another instrument's or registry's first warning. */
    @Test
    public void limitsRepeatsPerMetricAndRegistry() {
        CollectionWarnings first = new CollectionWarnings();
        CollectionWarnings second = new CollectionWarnings();
        long start = -10;
        long interval = TimeUnit.MINUTES.toNanos(1);

        Assert.assertEquals(Decision.WARN, first.acquire("a", start));
        Assert.assertEquals(Decision.REPEAT, first.acquire("a", start + interval - 1));
        Assert.assertEquals(Decision.WARN, first.acquire("b", start + interval - 1));
        Assert.assertEquals(Decision.WARN, second.acquire("a", start + interval - 1));
    }

    /** Untracked failures share a diagnostic when full; expired entries free capacity. */
    @Test
    public void sharesOverflowAndReusesExpiredCapacity() {
        CollectionWarnings limiter = new CollectionWarnings();
        long interval = TimeUnit.MINUTES.toNanos(1);
        for (int i = 0; i < 256; i++) {
            Assert.assertEquals(Decision.WARN, limiter.acquire("metric" + i, 0));
        }

        Assert.assertEquals(Decision.OVERFLOW, limiter.acquire("overflow", 1));
        Assert.assertEquals(Decision.REPEAT, limiter.acquire("another", interval - 1));
        Assert.assertEquals(Decision.REPEAT, limiter.acquire("metric0", interval - 1));
        for (int i = 0; i < 256; i++) {
            Assert.assertEquals(Decision.WARN, limiter.acquire("metric" + i, interval));
        }
        Assert.assertEquals(Decision.REPEAT, limiter.acquire("another", interval));
        Assert.assertEquals(Decision.OVERFLOW, limiter.acquire("another", interval + 1));
    }
}
