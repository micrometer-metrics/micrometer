/*
 * Copyright 2026 VMware, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micrometer.nativeimage;

import io.micrometer.jakarta9.instrument.jms.JmsInstrumentation;
import io.micrometer.observation.ObservationRegistry;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Session;
import jakarta.jms.TopicSubscriber;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the dynamic proxies Micrometer creates for JMS instrumentation work in a
 * native image. The provider doubles deliberately use sub-interfaces of the JMS types so
 * that this test does not register the exact proxy classes Micrometer needs, like a real
 * JMS provider would not.
 */
class JmsNativeTests {

    interface ProviderSession extends Session {

    }

    interface ProviderProducer extends MessageProducer {

    }

    interface ProviderConsumer extends MessageConsumer {

    }

    interface ProviderSubscriber extends TopicSubscriber {

    }

    private final ClassLoader loader = getClass().getClassLoader();

    @Test
    void producerIsProxied() throws Exception {
        Object producer = Proxy.newProxyInstance(loader, new Class<?>[] { ProviderProducer.class }, (p, m, a) -> 7);
        Session session = instrument((p, m, a) -> producer);

        MessageProducer wrapped = session.createProducer(null);

        assertThat(wrapped).isNotSameAs(producer);
        assertThat(wrapped.getPriority()).isEqualTo(7);
    }

    @Test
    void consumerIsProxied() throws Exception {
        Object consumer = Proxy.newProxyInstance(loader, new Class<?>[] { ProviderConsumer.class }, (p, m, a) -> null);
        Session session = instrument((p, m, a) -> consumer);

        MessageConsumer wrapped = session.createConsumer(null);

        assertThat(wrapped).isNotSameAs(consumer).isNotInstanceOf(TopicSubscriber.class);
        wrapped.close();
    }

    @Test
    void durableSubscriberIsProxied() throws Exception {
        Object subscriber = Proxy.newProxyInstance(loader, new Class<?>[] { ProviderSubscriber.class },
                (p, m, a) -> true);
        Session session = instrument((p, m, a) -> subscriber);

        TopicSubscriber wrapped = session.createDurableSubscriber(null, "test");

        assertThat(wrapped).isNotSameAs(subscriber);
        assertThat(wrapped.getNoLocal()).isTrue();
    }

    private Session instrument(InvocationHandler providerBehavior) {
        Session target = (Session) Proxy.newProxyInstance(loader, new Class<?>[] { ProviderSession.class },
                providerBehavior);
        return JmsInstrumentation.instrumentSession(target, ObservationRegistry.NOOP);
    }

}
