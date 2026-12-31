/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.egovframe.boot.logging;

import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EgovLoggingStarterTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Application {
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void logsRequestTraceFromConfigDataAndClearsMdcOnFailure(CapturedOutput output) {
        try (var context = new SpringApplicationBuilder(Application.class).web(WebApplicationType.NONE)
                .run("--spring.config.location=classpath:trace.properties")) {
            assertThat(context.getEnvironment().getProperty("logging.pattern.correlation"))
                    .isEqualTo("[%X{requestTrace:-},%X{requestSpan:-}] ");

            Filter[] filters = context.getBeanProvider(FilterRegistrationBean.class).orderedStream()
                    .map(FilterRegistrationBean::getFilter).toArray(Filter[]::new);
            MockFilterChain chain = new MockFilterChain(new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) throws ServletException {
                    response.setHeader("X-Trace-Id", MDC.get("requestTrace"));
                    // Tomcat 은 예외가 전파되면 설정된 상태와 무관하게 500 으로 응답
                    response.setStatus(503);
                    throw new ServletException("unavailable");
                }
            }, filters);
            MockHttpServletResponse response = new MockHttpServletResponse();
            assertThrows(ServletException.class,
                    () -> chain.doFilter(new MockHttpServletRequest("GET", "/records"), response));

            String traceId = response.getHeader("X-Trace-Id");
            assertThat(traceId).isNotBlank();
            assertThat(output.getOut().lines()).anyMatch(line ->
                    line.contains("[" + traceId + ",]") && line.contains("GET /records - status=500"));
            assertThat(MDC.get("requestTrace")).isNull();
            assertThat(MDC.get("requestSpan")).isNull();
        }
    }
}
