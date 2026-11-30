/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.arquillian.container.glassfish.pool.inprocess.it;

import static ee.omnifish.arquillian.container.glassfish.pool.inprocess.it.Http.get;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

import java.net.URL;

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
 * A WAR whose class the test class path has too reads a file only the WAR
 * has, through that class, as the Security TCK's InvalidRedirectURIIT does:
 * GlassFish runs in a class loader of its own, so the WAR gets its own copy.
 */
@ExtendWith(ArquillianExtension.class)
@RunAsClient
public class WarResourceIT {

    private static final String VALUE = "from the WAR";

    @Deployment(testable = false)
    public static WebArchive deployment() {
        return ShrinkWrap.create(WebArchive.class, "war-resource.war")
                .addClasses(WarConfig.class, WarConfigServlet.class)
                .addAsResource(new StringAsset("value=" + VALUE), WarConfig.FILE.substring(1));
    }

    @Test
    public void theWarsCopyOfTheClassReadsTheWarsFile(@ArquillianResource URL base) throws Exception {
        assertThat(WarConfig.value(), nullValue());
        assertThat(get(base, "war-config"), equalTo(VALUE));
    }
}
