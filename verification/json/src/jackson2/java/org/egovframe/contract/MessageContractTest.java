package org.egovframe.contract;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.egovframe.contract.model.Receipt;
import org.junit.jupiter.api.Test;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.support.MessageBuilder;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class MessageContractTest {
    @Test
    void generatedDtoRoundTrip() throws Exception {
        var codec = new MappingJackson2MessageConverter();
        codec.getObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        assertEquals("2.21.4", codec.getObjectMapper().version().toString());
        var input = MessageBuilder.withPayload(JsonContractTest.RECEIPT.getBytes(UTF_8)).build();
        var receipt = assertInstanceOf(Receipt.class, codec.fromMessage(input, Receipt.class));
        var output = codec.toMessage(receipt, null);
        assertNotNull(output);
        JSONAssert.assertEquals(JsonContractTest.RECEIPT, new String((byte[]) output.getPayload(), UTF_8), JSONCompareMode.STRICT);
    }
}
