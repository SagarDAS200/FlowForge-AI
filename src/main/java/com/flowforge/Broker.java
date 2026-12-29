package com.flowforge;

import com.fasterxml.jackson.databind.JsonNode;
import com.rabbitmq.client.Channel;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;

@Configuration
class BrokerTopology {
    static final String EXCHANGE="flowforge.events", JOBS="flowforge.jobs", DEAD="flowforge.dead";
    @Bean DirectExchange flowForgeExchange(){return new DirectExchange(EXCHANGE,true,false);}
    @Bean Queue jobQueue(){return QueueBuilder.durable(JOBS).build();}
    @Bean Queue deadQueue(){return QueueBuilder.durable(DEAD).build();}
    @Bean Binding jobBinding(DirectExchange flowForgeExchange,Queue jobQueue){return BindingBuilder.bind(jobQueue).to(flowForgeExchange).with("job.dispatch");}
    @Bean Binding deadBinding(DirectExchange flowForgeExchange,Queue deadQueue){return BindingBuilder.bind(deadQueue).to(flowForgeExchange).with("job.dead-lettered");}
}

@Component
@ConditionalOnProperty(name="flowforge.transport-enabled",havingValue="true",matchIfMissing=true)
public class Broker {
    private static final Logger log=LoggerFactory.getLogger(Broker.class);
    private final JobStore store; private final RabbitTemplate rabbit;private final Json json;private final Handlers handlers;
    private final ScheduledExecutorService renew=Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService work=Executors.newSingleThreadExecutor();
    private final UUID worker;
    public Broker(JobStore store,RabbitTemplate rabbit,Json json,Handlers handlers){
        this.store=store;this.rabbit=rabbit;this.json=json;this.handlers=handlers;this.worker=store.registerWorker();
    }
    @Scheduled(fixedDelayString="${flowforge.dispatch-poll-ms:2000}")
    public void publish(){
        store.claimEvent().ifPresent(e->{
            String route=e.eventType().equals("job.dead-lettered")?"job.dead-lettered":"job.dispatch";
            // Correlation ID is unique per publish claim; stable message ID is the event ID.
            CorrelationData correlation=new CorrelationData(e.id()+":"+e.token());
            MessageProperties props=new MessageProperties();props.setMessageId(e.id().toString());
            props.setContentType(MessageProperties.CONTENT_TYPE_JSON);props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            Message msg=new Message(json.write(Map.of("jobId",e.jobId(),"generation",e.generation(),"eventId",e.id())).getBytes(StandardCharsets.UTF_8),props);
            try{
                rabbit.send(BrokerTopology.EXCHANGE,route,msg,correlation);
                var confirm=correlation.getFuture().get(10,TimeUnit.SECONDS);
                if(confirm.ack() && correlation.getReturned()==null)store.confirm(e);
                else store.failEvent(e,correlation.getReturned()!=null?"Unroutable message":"Broker NACK");
            }catch(InterruptedException interrupted){
                Thread.currentThread().interrupt();store.failEvent(e,"Publisher interrupted");
            }catch(Exception ex){log.warn("Publish attempt failed for {}",e.id());store.failEvent(e,"Publish failed or confirm timed out");}
        });
    }
    @Scheduled(fixedDelayString="${flowforge.recovery-poll-ms:10000}")
    void recover(){store.recoverExpiredEvents();store.recoverExpiredJobs();store.workerHeartbeat(worker);}

    @RabbitListener(queues=BrokerTopology.JOBS)
    public void receive(Message message,Channel channel) throws Exception{
        long tag=message.getMessageProperties().getDeliveryTag();
        UUID id;long generation;
        try{
            JsonNode data=json.read(new String(message.getBody(),StandardCharsets.UTF_8));
            id=UUID.fromString(data.path("jobId").asText());generation=data.path("generation").asLong(-1);
            if(generation<1)throw new IllegalArgumentException();
        }catch(Exception malformed){channel.basicReject(tag,false);log.warn("Rejected malformed transport message");return;}
        try{
            var maybe=store.claimJob(id,generation,worker);
            if(maybe.isEmpty()){channel.basicAck(tag,false);return;}
            JobStore.Claim claim=maybe.get();
            Future<JsonNode> future=work.submit(()->handlers.execute(claim));
            ScheduledFuture<?> heartbeat=renew.scheduleAtFixedRate(()->{
                try{if(!store.heartbeat(claim))future.cancel(true);}
                catch(Exception failure){future.cancel(true);log.warn("Lease renewal failed for {}",claim.jobId());}
            },10,10,TimeUnit.SECONDS);
            try{
                JsonNode result=null;String error=null;boolean retryable=false;
                try{result=future.get(claim.timeoutSeconds(),TimeUnit.SECONDS);}
                catch(TimeoutException timeout){future.cancel(true);error="Handler timed out";retryable=true;}
                catch(CancellationException lost){error="Lease lost or execution cancelled";retryable=true;}
                catch(ExecutionException e){
                    retryable=e.getCause() instanceof Handlers.RetryableFailure;
                    error=retryable?"Simulated transient failure":"Handler rejected input";
                }
                store.finish(claim,result,error,retryable);
            }finally{heartbeat.cancel(false);future.cancel(true);}
            // The transaction has completed before the ACK.
            channel.basicAck(tag,false);
        }catch(Exception ex){
            log.warn("Delivery failed for {}; requesting redelivery",id,ex);
            channel.basicNack(tag,false,true);
            if(ex instanceof InterruptedException)Thread.currentThread().interrupt();
        }
    }
    @PreDestroy
    void shutdown(){renew.shutdownNow();work.shutdownNow();try{store.deactivate(worker);}catch(Exception ignored){}}
}
