/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.arquillian.container.glassfish.pool.embedded.it;

import static ee.omnifish.arquillian.container.glassfish.pool.embedded.it.Http.get;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

import java.net.URL;
import java.net.URLEncoder;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.OperateOnDeployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit5.ArquillianExtension;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Two archives of one test, on the one container: a provider and its client,
 * as a test of an OpenID client deploys them. The second gets a GlassFish
 * Embedded of its own, on a slot of its own, while the first one's runs, and
 * each injected URL reaches its own archive. The client reaches the provider
 * at the URL the test passes it, not on its own port.
 */
@ExtendWith(ArquillianExtension.class)
@RunAsClient
public class TwoDeploymentsIT {

    @Deployment(name = "provider", testable = false)
    public static WebArchive provider() {
        return Archives.marked("provider.war", "provider");
    }

    @Deployment(name = "client", testable = false)
    public static WebArchive client() {
        return Archives.marked("client.war", "client").addClass(HttpsClientServlet.class);
    }

    @Test
    public void theClientReachesTheProviderAtTheUrlItsGiven(
            @ArquillianResource @OperateOnDeployment("provider") URL provider,
            @ArquillianResource @OperateOnDeployment("client") URL client) throws Exception {
        assertThat(provider.getPort(), not(equalTo(client.getPort())));
        assertThat(get(provider, "marker"), equalTo("provider"));
        assertThat(get(client, "marker"), equalTo("client"));

        String providersMarker = new URL(provider, "marker").toString();
        assertThat(get(client, "fetch?url=" + URLEncoder.encode(providersMarker, UTF_8)), equalTo("provider"));
    }
}
