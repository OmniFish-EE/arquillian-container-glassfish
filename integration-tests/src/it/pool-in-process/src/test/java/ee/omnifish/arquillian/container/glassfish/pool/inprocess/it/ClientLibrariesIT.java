/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.arquillian.container.glassfish.pool.inprocess.it;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

import java.net.URL;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit5.ArquillianExtension;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;

/**
 * The tests keep libraries of their own, which GlassFish has other versions
 * of, as the Security TCK's tests do: glassfish-client-ee11's REST client,
 * with Grizzly 4.0.2 through Tyrus, and YAML, which GlassFish doesn't carry.
 * GlassFish runs in a class loader of its own, so neither masks the other.
 */
@ExtendWith(ArquillianExtension.class)
@RunAsClient
public class ClientLibrariesIT {

    @Deployment(testable = false)
    public static WebArchive deployment() {
        return ShrinkWrap.create(WebArchive.class, "client-libraries.war").addClass(GrizzlyServlet.class);
    }

    /**
     * The test's Grizzly and GlassFish's load from different JARs, which
     * shows the isolation also where the versions don't clash.
     */
    @Test
    public void theTestsAndGlassFishHaveAGrizzlyEach(@ArquillianResource URL base) throws Exception {
        String yaml;
        Client client = ClientBuilder.newClient();
        try {
            yaml = client.target(new URL(base, "grizzly").toURI()).request().get(String.class);
        } finally {
            client.close();
        }
        String glassfishs = new YAMLMapper().readTree(yaml).get("grizzly").asText();
        String tests = String.valueOf(Class.forName("org.glassfish.grizzly.Grizzly").getProtectionDomain()
                .getCodeSource().getLocation());

        assertThat(tests, containsString("grizzly-framework"));
        assertThat(glassfishs, not(tests));
    }
}
