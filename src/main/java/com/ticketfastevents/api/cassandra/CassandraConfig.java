package com.ticketfastevents.api.cassandra;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Configuración del módulo de analítica en Cassandra.
 * Solo se activa con ticketfast.cassandra.enabled=true (variable CASSANDRA_ENABLED),
 * por lo que, si no está activada, la aplicación funciona exactamente como antes.
 */
@Configuration
@EnableAsync
@ConditionalOnProperty(prefix = "ticketfast.cassandra", name = "enabled", havingValue = "true")
public class CassandraConfig {

    /**
     * Hilos dedicados a escribir en Cassandra. Si la cola se llena durante un pico,
     * los registros sobrantes se descartan para no frenar nunca la venta de entradas.
     */
    @Bean(name = "auditoriaExecutor")
    public Executor auditoriaExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(10_000);
        executor.setThreadNamePrefix("cassandra-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardPolicy());
        executor.initialize();
        return executor;
    }
}
