package com.ticketfastevents.api.cassandra;

/**
 * Tipos de hechos del flujo de compra que se registran en la bitácora de Cassandra.
 */
public enum TipoEventoCompra {
    RESERVA_CREADA,
    RESERVA_RECHAZADA,
    RESERVA_LIBERADA,
    ORDEN_CREADA,
    ORDEN_RECHAZADA,
    PAGO_APROBADO,
    PAGO_RECHAZADO,
    PAGO_FALLIDO,
    PAGO_REINTENTO,
    ENTRADA_EMITIDA
}
