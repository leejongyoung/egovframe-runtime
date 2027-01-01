package org.egovframe.transition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.egovframe.rte.itl.integration.EgovIntegrationMessage;
import org.egovframe.rte.itl.integration.EgovIntegrationMessageHeader.ResultCode;
import org.egovframe.rte.itl.integration.message.simple.SimpleMessage;
import org.egovframe.rte.itl.integration.message.simple.SimpleMessageHeader;
import org.egovframe.rte.itl.integration.message.typed.TypedMap;
import org.egovframe.rte.itl.integration.metadata.RecordTypeDefinition;
import org.egovframe.rte.itl.integration.metadata.RecordTypeFieldDefinition;
import org.egovframe.rte.itl.integration.support.AbstractService;
import org.egovframe.rte.itl.integration.type.NoSuchTypeException;
import org.egovframe.rte.itl.integration.type.RecordType;
import org.egovframe.rte.itl.integration.type.support.TypeLoaderUsingMetadata;
import org.egovframe.rte.psl.data.jpa.audit.EgovMdcAuditorAware;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.integration.channel.DirectChannel;
import org.springframework.integration.channel.QueueChannel;
import org.springframework.jdbc.core.JdbcTemplate;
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
    @Autowired JdbcTemplate jdbc;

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

    @Test
    void typedMessageIsDeliveredAfterMissingMetadataIsRegistered() {
        jdbc.execute("create table message_fields (type_id varchar(20), position int, name varchar(20), field_type varchar(20))");
        try {
            jdbc.batchUpdate("insert into message_fields values (?, ?, ?, ?)", List.of(
                    new Object[] {"request", 1, "items", "item[]"}, new Object[] {"request", 2, "id", "long"},
                    new Object[] {"request", 3, "sender", "sender"}, new Object[] {"item", 1, "request", "request"}));
            var types = new TypeLoaderUsingMetadata(this::messageType);
            assertThatThrownBy(() -> types.getType("request")).isInstanceOf(NoSuchTypeException.class);

            jdbc.update("insert into message_fields values ('sender', 1, 'name', 'string')");
            assertThat(types.getType("request").isAssignableFrom(Map.class)).isTrue();
            var parcel = parcels.saveAndFlush(new Parcel("광주"));
            var item = new TypedMap((RecordType) types.getType("item"),
                    Map.of("request", Map.of("id", parcel.id, "sender", Map.of("name", "접수처"))));
            var header = new SimpleMessageHeader();
            header.setIntegrationId("dispatch-2");
            var request = new SimpleMessage(header, (TypedMap) item.get("request"), Map.of("label", "등기"));
            assertThat(requests.send(MessageBuilder.withPayload(request).build(), 1000)).isTrue();
            var response = replies.receive(1000);
            assertThat(response).isNotNull();
            assertThat(((SimpleMessage) response.getPayload()).getBody()).containsExactlyEntriesOf(Map.of("name", "광주"));
            assertThat(replies.receive(0)).isNull();
        } finally {
            jdbc.execute("drop table message_fields");
        }
    }

    @Test
    void softDeleteKeepsConcurrentUpdate() throws Exception {
        Long id = parcels.saveAndFlush(new Parcel("수정 전")).id;
        var executor = Executors.newSingleThreadExecutor();
        try {
            var deletion = transactions.execute(status -> {
                jdbc.update("update parcel set name='수정 후' where id=?", id);
                var waiting = executor.submit(() -> parcels.softDeleteById(id));
                assertThatThrownBy(() -> waiting.get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
                return waiting;
            });
            deletion.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        var deleted = parcels.findById(id).orElseThrow();
        assertThat(deleted.isDeleted()).isTrue();
        assertThat(deleted.name).isEqualTo("수정 후");
    }

    @Test
    void providerFailureIsReturnedThroughTheChannelAndCanBeRetried() {
        var service = new AbstractService("parcel", 5000) {
            @Override
            public EgovIntegrationMessage createRequestMessage() {
                return new SimpleMessage(new SimpleMessageHeader());
            }

            @Override
            protected EgovIntegrationMessage doSend(EgovIntegrationMessage request) {
                var parcel = parcels.findById((Long) request.getBody().get("id")).orElseThrow();
                return new SimpleMessage(request.getHeader(), Map.of("name", parcel.name));
            }
        };
        var input = new DirectChannel();
        var output = new QueueChannel(1);
        input.subscribe(message -> output.send(MessageBuilder.withPayload(service.sendSync((SimpleMessage) message.getPayload()))
                .copyHeaders(message.getHeaders()).build()));
        var header = new SimpleMessageHeader();
        header.setIntegrationId("parcel-1");

        var missing = new SimpleMessage(header, Map.of("id", -1L));
        assertThat(input.send(MessageBuilder.withPayload(missing).setHeader("correlationId", "r9").build())).isTrue();
        var failure = output.receive(1000);
        assertThat(failure.getHeaders().get("correlationId")).isEqualTo("r9");
        var failed = (EgovIntegrationMessage) failure.getPayload();
        assertThat(failed.getHeader().getResultCode()).isEqualTo(ResultCode.FAIL_IN_SENDING_REQUEST);
        assertThat(failed.getHeader().getIntegrationId()).isEqualTo("parcel-1");

        var parcel = parcels.saveAndFlush(new Parcel("부산"));
        assertThat(input.send(MessageBuilder.withPayload(new SimpleMessage(header, Map.of("id", parcel.id))).build())).isTrue();
        assertThat(((EgovIntegrationMessage) output.receive(1000).getPayload()).getBody()).containsExactlyEntriesOf(Map.of("name", "부산"));
    }

    private RecordTypeDefinition messageType(String id) {
        var fields = new LinkedHashMap<String, RecordTypeFieldDefinition>();
        jdbc.query("select name, field_type from message_fields where type_id=? order by position",
                row -> { fields.put(row.getString(1), new RecordTypeFieldDefinition(row.getString(2))); }, id);
        return fields.isEmpty() ? null : new RecordTypeDefinition(id, id, null, fields);
    }
}
