/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.arquillian.container.glassfish.pool.inprocess.it;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit5.ArquillianExtension;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * A user that a post-boot create-file-user made logs in to the file realm:
 * GlassFish Embedded has no login.conf of its own since 7.1.0, so the slot's
 * domain directory brings one.
 */
@ExtendWith(ArquillianExtension.class)
@RunAsClient
public class FileRealmLoginIT {

    private static final String WEB_XML = "<web-app xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"6.0\">"
            + "<login-config><auth-method>BASIC</auth-method><realm-name>file</realm-name></login-config>"
            + "</web-app>";

    private static final String GLASSFISH_WEB_XML = "<glassfish-web-app><security-role-mapping>"
            + "<role-name>g1</role-name><group-name>g1</group-name>"
            + "</security-role-mapping></glassfish-web-app>";

    @Deployment(testable = false)
    public static WebArchive deployment() {
        return ShrinkWrap.create(WebArchive.class, "login.war")
                .addClass(UserServlet.class)
                .setWebXML(new StringAsset(WEB_XML))
                .addAsWebInfResource(new StringAsset(GLASSFISH_WEB_XML), "glassfish-web.xml");
    }

    /** A wrong password doesn't, so the right one passes for the right reason. */
    @Test
    public void aUserOfAPostBootCommandLogsInToTheFileRealm(@ArquillianResource URL base) throws Exception {
        assertThat(get(base, "alice", "secret1"), equalTo("200 alice"));
        assertThat(get(base, "alice", "wrong"), equalTo("401"));
    }

    /** The status of the user page with BASIC credentials, and its body when it's 200. */
    private static String get(URL base, String user, String password) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(base, "user").openConnection();
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(30_000);
        connection.setRequestProperty("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)));
        int status = connection.getResponseCode();
        if (status != 200) {
            return String.valueOf(status);
        }

        try (InputStream in = connection.getInputStream()) {
            return status + " " + new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
