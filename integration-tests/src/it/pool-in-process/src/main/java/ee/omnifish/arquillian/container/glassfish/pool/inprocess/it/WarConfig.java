/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.arquillian.container.glassfish.pool.inprocess.it;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Properties;

/**
 * Reads a file its WAR carries through its own class, as the Security TCK's
 * OpenIdConfig does: in src/main/java, so also in target/classes, on the
 * test class path, where the file isn't.
 */
public final class WarConfig {

    static final String FILE = "/war-only.properties";

    private WarConfig() {
    }

    /** The file's {@code value}, or {@code null} when this copy of the class doesn't find the file. */
    public static String value() {
        try (InputStream in = WarConfig.class.getResourceAsStream(FILE)) {
            if (in == null) {
                return null;
            }

            Properties properties = new Properties();
            properties.load(in);
            return properties.getProperty("value");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
