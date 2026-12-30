package org.egovframe.contract;

import org.egovframe.contract.model.Receipt;
import org.junit.jupiter.api.Test;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.support.MessageBuilder;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class MessageContractTest {
    @Test
    void generatedDtoRoundTrip() throws Exception {
        var mapper = JsonMapper.builder().build();
        assertEquals("3.1.9", mapper.version().toString());
        var codec = new JacksonJsonMessageConverter(mapper);
        var input = MessageBuilder.withPayload(JsonContractTest.RECEIPT.getBytes(UTF_8)).build();
        var receipt = assertInstanceOf(Receipt.class, codec.fromMessage(input, Receipt.class));
        var output = codec.toMessage(receipt, null);
        assertNotNull(output);
        JSONAssert.assertEquals(JsonContractTest.RECEIPT, new String((byte[]) output.getPayload(), UTF_8), JSONCompareMode.STRICT);
    }
}
