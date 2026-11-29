package com.ticketfastevents.api.cassandra;

import com.ticketfastevents.api.dto.OrdenCompraRequest;
import com.ticketfastevents.api.dto.OrdenCompraResponse;
import com.ticketfastevents.api.dto.PagoRequest;
import com.ticketfastevents.api.dto.PagoResponse;
import com.ticketfastevents.api.model.Pago;
import com.ticketfastevents.api.model.Reserva;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.AfterReturning;
import org.aspectj.lang.annotation.AfterThrowing;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

/**
 * Observa los servicios existentes (ReservaService, OrdenCompraService y PagoService)
 * SIN modificarlos: cuando terminan, publica un EventoCompra que luego se guarda en
 * Cassandra en segundo plano. Cualquier error aquí se ignora para no afectar la compra.
 */
@Aspect
@Component
@ConditionalOnProperty(prefix = "ticketfast.cassandra", name = "enabled", havingValue = "true")
public class AuditoriaCompraAspect {

    private static final Logger log = LoggerFactory.getLogger(AuditoriaCompraAspect.class);
    private static final String SERVICIOS = "com.ticketfastevents.api.service.";

    private final ApplicationEventPublisher publisher;

    public AuditoriaCompraAspect(ApplicationEventPublisher publisher) {
        this.publisher = publisher;
    }

    // ---------------------------------------------------------------- reservas (Redis)

    @AfterReturning(pointcut = "execution(* " + SERVICIOS + "ReservaService.reservar(..))", returning = "reserva", argNames = "reserva")
    public void reservaCreada(Reserva reserva) {
        publicar(new EventoCompra(TipoEventoCompra.RESERVA_CREADA, Instant.now(),
                reserva.eventoId(), reserva.usuarioId(), reserva.codigoZona(), reserva.codigoAsiento(),
                null, null, "Bloqueo temporal de 10 minutos en Redis"));
    }

    @AfterThrowing(pointcut = "execution(* " + SERVICIOS + "ReservaService.reservar(..))", throwing = "error", argNames = "error")
    public void reservaRechazada(JoinPoint jp, Throwable error) {
        Object[] a = jp.getArgs(); // eventoId, sedeId, codigoZona, codigoAsiento, usuarioId
        publicar(new EventoCompra(TipoEventoCompra.RESERVA_RECHAZADA, Instant.now(),
                texto(a, 0), texto(a, 4), texto(a, 2), texto(a, 3),
                null, null, motivo(error)));
    }

    @AfterReturning(pointcut = "execution(* " + SERVICIOS + "ReservaService.liberarReserva(..))")
    public void reservaLiberada(JoinPoint jp) {
        Object[] a = jp.getArgs(); // eventoId, sedeId, codigoZona, codigoAsiento, tokenReserva
        publicar(new EventoCompra(TipoEventoCompra.RESERVA_LIBERADA, Instant.now(),
                texto(a, 0), null, texto(a, 2), texto(a, 3),
                null, null, "Reserva liberada en Redis"));
    }

    // ---------------------------------------------------------------- órdenes (MongoDB)

    @AfterReturning(pointcut = "execution(* " + SERVICIOS + "OrdenCompraService.crear(..))", returning = "orden", argNames = "orden")
    public void ordenCreada(OrdenCompraResponse orden) {
        publicar(new EventoCompra(TipoEventoCompra.ORDEN_CREADA, Instant.now(),
                orden.eventoId(), orden.usuarioId(), orden.codigoZona(), orden.codigoAsiento(),
                orden.id(), orden.importe(), "Orden en estado " + orden.estado()));
    }

    @AfterThrowing(pointcut = "execution(* " + SERVICIOS + "OrdenCompraService.crear(..))", throwing = "error", argNames = "error")
    public void ordenRechazada(JoinPoint jp, Throwable error) {
        if (jp.getArgs().length > 0 && jp.getArgs()[0] instanceof OrdenCompraRequest r) {
            publicar(new EventoCompra(TipoEventoCompra.ORDEN_RECHAZADA, Instant.now(),
                    r.eventoId(), r.usuarioId(), r.codigoZona(), r.codigoAsiento(),
                    null, null, motivo(error)));
        }
    }

    // ---------------------------------------------------------------- pagos (MongoDB)

    @Around("execution(* " + SERVICIOS + "PagoService.procesarPago(..))")
    public Object pago(ProceedingJoinPoint pjp) throws Throwable {
        Instant inicio = Instant.now();
        String ordenId = null;
        if (pjp.getArgs().length > 0 && pjp.getArgs()[0] instanceof PagoRequest r) {
            ordenId = r.ordenCompraId();
        }

        Object resultado;
        try {
            resultado = pjp.proceed();
        } catch (Throwable error) {
            publicar(new EventoCompra(TipoEventoCompra.PAGO_FALLIDO, Instant.now(),
                    null, null, null, null, ordenId, null, motivo(error)));
            throw error;
        }

        try {
            if (resultado instanceof PagoResponse p) {
                registrarPago(p, inicio);
            }
        } catch (Exception e) {
            log.debug("No se pudo preparar el registro del pago: {}", e.getMessage());
        }
        return resultado;
    }

    private void registrarPago(PagoResponse p, Instant inicio) {
        // Si el pago ya existía (fecha anterior a esta petición), es un reintento idempotente.
        boolean esReintento = p.fechaPago() != null && p.fechaPago().isBefore(inicio);
        TipoEventoCompra tipo = esReintento
                ? TipoEventoCompra.PAGO_REINTENTO
                : (p.estado() == Pago.EstadoPago.APROBADO ? TipoEventoCompra.PAGO_APROBADO : TipoEventoCompra.PAGO_RECHAZADO);

        String detalle = "Ref. " + p.referenciaTransaccion()
                + (p.motivoRechazo() != null ? " - " + p.motivoRechazo() : "");

        publicar(new EventoCompra(tipo, Instant.now(), null, null, null, null,
                p.ordenCompraId(), p.monto(), detalle));

        if (!esReintento && p.entrada() != null) {
            var en = p.entrada();
            publicar(new EventoCompra(TipoEventoCompra.ENTRADA_EMITIDA, Instant.now(),
                    en.eventoId(), en.usuarioId(), en.codigoZona(), en.codigoAsiento(),
                    en.ordenCompraId(), en.precio(), "Ticket " + en.codigoTicket()));
        }
    }

    // ---------------------------------------------------------------- utilidades

    private void publicar(EventoCompra evento) {
        try {
            publisher.publishEvent(evento);
        } catch (Exception e) {
            log.debug("No se pudo publicar el evento de auditoría: {}", e.getMessage());
        }
    }

    private static String texto(Object[] args, int i) {
        return args != null && args.length > i && args[i] != null ? args[i].toString().trim() : null;
    }

    private static String motivo(Throwable error) {
        if (error instanceof ResponseStatusException rse) {
            return rse.getStatusCode().value() + " - " + rse.getReason();
        }
        return error.getClass().getSimpleName() + " - " + error.getMessage();
    }
}
