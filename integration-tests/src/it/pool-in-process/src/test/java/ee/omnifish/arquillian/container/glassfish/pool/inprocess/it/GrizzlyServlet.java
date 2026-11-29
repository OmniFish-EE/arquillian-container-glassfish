/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */
package ee.omnifish.arquillian.container.glassfish.pool.inprocess.it;

import java.io.IOException;

import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Says, as YAML, where GlassFish's Grizzly loaded from: through the class
 * loader of the request, which is GlassFish's own.
 */
@WebServlet(urlPatterns = "/grizzly")
public class GrizzlyServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        try {
            Class<?> grizzly = req.getClass().getClassLoader().loadClass("org.glassfish.grizzly.Grizzly");
            resp.setContentType("application/yaml");
            resp.getWriter().print("grizzly: \"" + grizzly.getProtectionDomain().getCodeSource().getLocation() + "\"\n");
        } catch (ClassNotFoundException e) {
            throw new ServletException(e);
        }
    }
}
