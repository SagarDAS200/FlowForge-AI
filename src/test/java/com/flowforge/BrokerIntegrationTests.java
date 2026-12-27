package com.flowforge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named="FLOWFORGE_BROKER_TESTS",matches="true")
@SpringBootTest(properties={"flowforge.transport-enabled=true","spring.rabbitmq.listener.simple.auto-startup=true",
    "flowforge.bootstrap-key=broker-integration-test-key-not-for-production"})
class BrokerIntegrationTests {
    @DynamicPropertySource static void db(DynamicPropertyRegistry r){
        String url=System.getenv("FLOWFORGE_TEST_DB_URL");
        if(url==null||!url.matches("jdbc:postgresql://[^/]+/flowforge_test(?:\\?.*)?"))throw new IllegalStateException("Set disposable flowforge_test JDBC URL");
        r.add("spring.datasource.url",()->url);
        r.add("spring.datasource.username",()->System.getenv().getOrDefault("FLOWFORGE_TEST_DB_USER","flowforge"));
        r.add("spring.datasource.password",()->System.getenv().getOrDefault("FLOWFORGE_TEST_DB_PASSWORD","flowforge"));
    }
    @Autowired JobStore jobs;
    @Autowired TenantAccess access;
    @Autowired JdbcTemplate db;
    @Autowired RabbitTemplate rabbit;
    @Autowired ObjectMapper mapper;

    @Test void realBrokerDispatchRetryAndDuplicateDelivery(){
        UUID team=access.require("broker-integration-test-key-not-for-production").team();
        UUID id=jobs.submit(team,"demo-failure",mapper.createObjectNode().put("failUntilAttempt",1),null,3,30,0);
        await().atMost(35,TimeUnit.SECONDS).untilAsserted(()->{
            assertThat(db.queryForObject("SELECT status::text FROM jobs WHERE id=?",String.class,id)).isEqualTo("completed");
            assertThat(db.queryForObject("SELECT attempt_count FROM jobs WHERE id=?",Integer.class,id)).isEqualTo(2);
        });
        rabbit.convertAndSend(BrokerTopology.EXCHANGE,"job.dispatch","{\"jobId\":\""+id+"\",\"generation\":1}");
        await().during(2,TimeUnit.SECONDS).atMost(5,TimeUnit.SECONDS).untilAsserted(()->
            assertThat(db.queryForObject("SELECT attempt_count FROM jobs WHERE id=?",Integer.class,id)).isEqualTo(2));
    }

    @Test void mandatoryUnroutableAckHasReturn() throws Exception{
        // An ACK is not sufficient for an unroutable mandatory message.
        CorrelationData data=new CorrelationData(UUID.randomUUID().toString());
        rabbit.send(BrokerTopology.EXCHANGE,"no.binding."+UUID.randomUUID(),new Message(new byte[]{1},new MessageProperties()),data);
        assertThat(data.getFuture().get(10,TimeUnit.SECONDS).isAck()).isTrue();
        assertThat(data.getReturned()).isNotNull();
    }
}
