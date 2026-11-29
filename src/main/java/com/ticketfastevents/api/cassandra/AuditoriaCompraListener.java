package com.ticketfastevents.api.cassandra;

import com.ticketfastevents.api.repository.OrdenCompraRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * Recibe los EventoCompra y los guarda en Cassandra en un hilo aparte
 * (executor "auditoriaExecutor"), fuera del camino crítico de la compra.
 */
@Component
@ConditionalOnProperty(prefix = "ticketfast.cassandra", name = "enabled", havingValue = "true")
public class AuditoriaCompraListener {

    private static final Logger log = LoggerFactory.getLogger(AuditoriaCompraListener.class);

    private final CassandraGateway gateway;
    private final OrdenCompraRepository ordenCompraRepository;

    public AuditoriaCompraListener(CassandraGateway gateway, OrdenCompraRepository ordenCompraRepository) {
        this.gateway = gateway;
        this.ordenCompraRepository = ordenCompraRepository;
    }

    @Async("auditoriaExecutor")
    @EventListener
    public void registrar(EventoCompra evento) {
        try {
            gateway.registrar(completar(evento));
        } catch (Exception e) {
            log.warn("No se pudo registrar {} en Cassandra: {}", evento.tipo(), e.getMessage());
        }
    }

    /** Los pagos solo traen el ID de la orden: se completa evento, usuario y zona leyendo la orden en MongoDB. */
    private EventoCompra completar(EventoCompra e) {
        if (e.eventoId() != null || e.ordenId() == null) {
            return e;
        }
        return ordenCompraRepository.findById(e.ordenId())
                .map(o -> e.conEvento(o.getEventoId(), o.getUsuarioId(), o.getCodigoZona(), o.getCodigoAsiento()))
                .orElse(e);
    }
}
