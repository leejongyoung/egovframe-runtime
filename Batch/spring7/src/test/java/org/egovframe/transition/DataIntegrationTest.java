package org.egovframe.transition;

import java.util.Map;
import java.util.NoSuchElementException;

import org.egovframe.rte.itl.integration.message.simple.SimpleMessage;
import org.egovframe.rte.itl.integration.message.simple.SimpleMessageHeader;
import org.egovframe.rte.psl.data.jpa.audit.EgovMdcAuditorAware;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.integration.channel.DirectChannel;
import org.springframework.integration.channel.QueueChannel;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class DataIntegrationTest {
    @Autowired ParcelRepository parcels;
    @Autowired TransactionTemplate transactions;
    @Autowired DirectChannel requests;
    @Autowired QueueChannel replies;

    @Test
    void auditSoftDeleteRollbackAndRestore() {
        try (var ignored = MDC.putCloseable(EgovMdcAuditorAware.MDC_USER_ID, "writer")) {
            Long id = parcels.saveAndFlush(new Parcel("서울")).id;
            var saved = parcels.findById(id).orElseThrow();
            assertThat(saved.getCreatedBy()).isEqualTo("writer");
            assertThat(saved.getCreatedDate()).isNotNull();
            transactions.executeWithoutResult(status -> {
                parcels.softDeleteById(id);
                assertThat(parcels.activeNames("서울")).isEmpty();
                status.setRollbackOnly();
            });
            assertThat(parcels.activeNames("서울")).containsExactly("서울");
            MDC.put(EgovMdcAuditorAware.MDC_USER_ID, "editor");
            parcels.softDeleteById(id);
            assertThat(parcels.activeNames("서울")).isEmpty();
            var deleted = parcels.findById(id).orElseThrow();
            assertThat(deleted.getCreatedBy()).isEqualTo("writer");
            assertThat(deleted.getModifiedBy()).isEqualTo("editor");
            parcels.restore(deleted);
            assertThat(parcels.activeNames("서울")).containsExactly("서울");
        }
    }

    @Test
    void transferEnvelopeAndHeadersOnceAndRejectUnknownParcel() {
        var parcel = parcels.saveAndFlush(new Parcel("대전"));
        var header = new SimpleMessageHeader();
        header.setIntegrationId("dispatch-1");
        var request = new SimpleMessage(header, Map.of("id", parcel.id), Map.of("label", "등기"));
        assertThat(requests.send(MessageBuilder.withPayload(request).setHeader("correlationId", "r1").build(), 1000)).isTrue();
        var response = replies.receive(1000);
        assertThat(response).isNotNull();
        assertThat(response.getHeaders().get("correlationId")).isEqualTo("r1");
        var payload = (SimpleMessage) response.getPayload();
        assertThat(payload.getHeader().getIntegrationId()).isEqualTo("dispatch-1");
        assertThat(payload.getBody()).containsExactlyEntriesOf(Map.of("name", "대전"));
        assertThat(payload.getAttachment("label")).isEqualTo("등기");
        assertThat(replies.receive(0)).isNull();
        var missing = new SimpleMessage(header, Map.of("id", -1L));
        assertThatThrownBy(() -> requests.send(MessageBuilder.withPayload(missing).build(), 1000))
                .isInstanceOf(MessagingException.class).hasRootCauseInstanceOf(NoSuchElementException.class);
        assertThat(replies.receive(0)).isNull();
    }
}
