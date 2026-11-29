package com.ticketfastevents.api.cassandra;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Hecho inmutable del flujo de compra. Se publica desde el aspecto de auditoría
 * y se escribe en Cassandra de forma asíncrona.
 */
public record EventoCompra(
        TipoEventoCompra tipo,
        Instant ocurridoEn,
        String eventoId,
        String usuarioId,
        String zona,
        String asiento,
        String ordenId,
        BigDecimal monto,
        String detalle
) {

    public EventoCompra conEvento(String nuevoEventoId, String nuevoUsuarioId, String nuevaZona, String nuevoAsiento) {
        return new EventoCompra(
                tipo,
                ocurridoEn,
                eventoId != null ? eventoId : nuevoEventoId,
                usuarioId != null ? usuarioId : nuevoUsuarioId,
                zona != null ? zona : nuevaZona,
                asiento != null ? asiento : nuevoAsiento,
                ordenId,
                monto,
                detalle
        );
    }
}
