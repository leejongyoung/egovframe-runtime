package org.egovframe.contract;

import java.net.URI;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.egovframe.rte.fdl.cmmn.exception.EgovBizException;
import org.egovframe.rte.fdl.cmmn.exception.EgovErrorMessage;
import org.egovframe.rte.ptl.mvc.bind.exception.EgovRestExceptionHandler;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.SpringVersion;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.client.MockMvcClientHttpRequestFactory;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringJUnitWebConfig(JsonContractTest.App.class)
@TestPropertySource(properties = {"springdoc.api-docs.version=OPENAPI_3_0", "springdoc.override-with-generic-response=false"})
class JsonContractTest {
    static final String RECEIPT = """
            {"officeName":"서울 민원실","received":"2024-02-29","state":"RECEIVED","memo":null}
            """;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({Items.class, Advice.class})
    static class App {}

    @RestControllerAdvice
    static class Advice extends EgovRestExceptionHandler {}

    enum State { RECEIVED, RETURNED }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(requiredProperties = {"officeName", "received", "state"})
    record Receipt(String officeName, @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDate received,
                   State state, @Schema(nullable = true) String memo) {}

    @Schema(requiredProperties = {"detail", "instance", "status", "timestamp", "title", "type"})
    record Problem(URI type, String title, int status, String detail, URI instance,
                   OffsetDateTime timestamp, String messageKey) {}

    @RestController
    static class Items {
        @PostMapping(value = "/items", consumes = "application/json", produces = "application/json")
        @Operation(operationId = "submit", responses = {
            @ApiResponse(responseCode = "200", description = "OK",
                content = @Content(mediaType = "application/json", schema = @Schema(implementation = Receipt.class))),
            @ApiResponse(responseCode = "400", description = "Bad Request",
                content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class))),
            @ApiResponse(responseCode = "405", description = "Method Not Allowed",
                content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
        })
        public Receipt submit(@RequestBody Receipt receipt) throws EgovBizException {
            if (receipt.state() == State.RETURNED) {
                throw new EgovBizException(new EgovErrorMessage("forms.required", "신청서를 선택하세요.",
                        "서버용 사유", "내부 처리 절차"), null);
            }
            return receipt;
        }
    }

    @Autowired WebApplicationContext context;
    private MockMvc mvc;

    @BeforeEach
    void selectCodec() {
        String boot = System.getProperty("boot.version");
        assertEquals(boot, SpringBootVersion.getVersion());
        assertEquals(switch (boot) {
            case "3.5.16" -> "6.2.19";
            case "4.1.4" -> "7.0.12";
            case "4.2.1" -> "7.1.1";
            default -> throw new AssertionError(boot);
        }, SpringVersion.getVersion());
        var converters = context.getBean(RequestMappingHandlerAdapter.class).getMessageConverters();
        var codec = converters.stream().filter(c -> c.canRead(Receipt.class, MediaType.APPLICATION_JSON)).findFirst().orElseThrow();
        assertEquals(boot.startsWith("3.") ? "MappingJackson2HttpMessageConverter" : "JacksonJsonHttpMessageConverter",
                codec.getClass().getSimpleName());
        assertSame(codec, converters.stream().filter(c -> c.canWrite(ProblemDetail.class, MediaType.APPLICATION_PROBLEM_JSON))
                .findFirst().orElseThrow());
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Test
    void mvcReceipt() throws Exception {
        var response = submit(RECEIPT);
        assertEquals(200, response.getStatus());
        assertEquals("application/json", response.getContentType());
        JSONAssert.assertEquals(RECEIPT, response.getContentAsString(UTF_8), JSONCompareMode.STRICT);
    }

    @Test
    void generatedClientReceipt() {
        var client = RestClient.builder().requestFactory(new MockMvcClientHttpRequestFactory(mvc)).build();
        var receipt = client.post().uri("http://localhost/items").contentType(MediaType.APPLICATION_JSON)
                .body(RECEIPT.getBytes(UTF_8)).retrieve().body(org.egovframe.contract.model.Receipt.class);
        assertNotNull(receipt);
        assertEquals("서울 민원실", receipt.getOfficeName());
        assertEquals(LocalDate.of(2024, 2, 29), receipt.getReceived());
        assertEquals("RECEIVED", receipt.getState().toString());
        assertNull(receipt.getMemo());
    }

    @Test
    void malformedJson() throws Exception {
        problem(submit("{\"officeName\":\"비공개 민원\",}"), 400, """
                {"type":"about:blank","status":400,"title":"Malformed Request",
                 "detail":"Request body could not be read.","instance":"/items"}
                """);
    }

    @Test
    void businessError() throws Exception {
        problem(submit(RECEIPT.replace("RECEIVED", "RETURNED")), 400, """
                {"type":"about:blank","status":400,"title":"Business Error","detail":"신청서를 선택하세요.",
                 "instance":"/items","messageKey":"forms.required"}
                """);
    }

    @Test
    void wrongMethod() throws Exception {
        var response = mvc.perform(get("/items?office=private")).andReturn().getResponse();
        assertEquals(List.of("POST"), response.getHeaders("Allow"));
        problem(response, 405, """
                {"type":"about:blank","status":405,"title":"Method Not Allowed",
                 "detail":"The request method is not supported for this resource.","instance":"/items"}
                """);
    }

    private MockHttpServletResponse submit(String input) throws Exception {
        return mvc.perform(post("/items").contentType(MediaType.APPLICATION_JSON).content(input.getBytes(UTF_8)))
                .andReturn().getResponse();
    }

    private static void problem(MockHttpServletResponse response, int status, String expected) throws Exception {
        assertEquals(status, response.getStatus());
        assertEquals("application/problem+json", response.getContentType());
        var actual = new JSONObject(response.getContentAsString(UTF_8));
        OffsetDateTime.parse(assertInstanceOf(String.class, actual.remove("timestamp")));
        JSONAssert.assertEquals(expected, actual, JSONCompareMode.STRICT);
    }

    @Test
    void webFluxReceipt() throws Exception {
        var result = WebTestClient.bindToController(new Items()).build().post().uri("/items")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(RECEIPT.getBytes(UTF_8)).exchange()
                .expectStatus().isOk().expectHeader().contentType(MediaType.APPLICATION_JSON).expectBody().returnResult();
        JSONAssert.assertEquals(RECEIPT, new String(result.getResponseBody(), UTF_8), JSONCompareMode.STRICT);
    }

    @Test
    void publishedOpenApiMatchesConsumer() throws Exception {
        var response = mvc.perform(get("/v3/api-docs")).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        var published = new JSONObject(response.getContentAsString(UTF_8));
        try (var input = getClass().getResourceAsStream("/contract.json")) {
            var expected = new JSONObject(new String(input.readAllBytes(), UTF_8));
            assertTrue(published.getString("openapi").startsWith("3.0."));
            var operation = published.getJSONObject("paths").getJSONObject("/items").getJSONObject("post");
            operation.remove("tags");
            for (String key : List.of("paths", "components")) {
                JSONAssert.assertEquals(expected.getJSONObject(key), published.getJSONObject(key), JSONCompareMode.NON_EXTENSIBLE);
            }
        }
    }
}
