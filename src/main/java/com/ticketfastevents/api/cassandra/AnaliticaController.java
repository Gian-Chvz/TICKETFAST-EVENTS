package com.ticketfastevents.api.cassandra;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Endpoints de solo lectura sobre Cassandra para el dashboard de administración.
 */
@Tag(name = "10. Analítica en tiempo real (Cassandra)", description = "Bitácora del flujo de compra y métricas de venta por evento (Requiere ROLE_ADMIN)")
@SecurityRequirement(name = "BearerAuth")
@PreAuthorize("hasRole('ADMIN')")
@RestController
@RequestMapping("/api/analitica")
@ConditionalOnProperty(prefix = "ticketfast.cassandra", name = "enabled", havingValue = "true")
public class AnaliticaController {

    private final CassandraGateway gateway;

    public AnaliticaController(CassandraGateway gateway) {
        this.gateway = gateway;
    }

    @Operation(summary = "Resumen completo para el dashboard de un evento")
    @GetMapping("/eventos/{eventoId}/dashboard")
    public Map<String, Object> dashboard(
            @PathVariable String eventoId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dia
    ) {
        LocalDate fecha = dia != null ? dia : LocalDate.now(gateway.zonaHoraria());

        List<Map<String, Object>> porZona = gateway.totalesPorZona(eventoId);
        Map<String, Long> totales = sumar(porZona);
        List<Map<String, Object>> bitacora = gateway.bitacoraEvento(eventoId, fecha, 5000);

        Map<String, Object> respuesta = new LinkedHashMap<>();
        respuesta.put("eventoId", eventoId);
        respuesta.put("dia", fecha);
        respuesta.put("cassandraDisponible", gateway.disponible());
        respuesta.put("totales", totales);
        respuesta.put("indicadores", indicadores(totales));
        respuesta.put("porZona", porZona);
        respuesta.put("porMinuto", porMinuto(gateway.metricasPorMinuto(eventoId, fecha)));
        respuesta.put("usuariosConMasRechazos", usuariosConMasRechazos(bitacora));
        respuesta.put("ultimosEventos", bitacora.stream().limit(25).toList());
        return respuesta;
    }

    @Operation(summary = "Bitácora de un evento en un día (más recientes primero)")
    @GetMapping("/eventos/{eventoId}/bitacora")
    public List<Map<String, Object>> bitacoraEvento(
            @PathVariable String eventoId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dia,
            @RequestParam(defaultValue = "100") int limite
    ) {
        LocalDate fecha = dia != null ? dia : LocalDate.now(gateway.zonaHoraria());
        return gateway.bitacoraEvento(eventoId, fecha, Math.min(Math.max(limite, 1), 5000));
    }

    @Operation(summary = "Historial de intentos y compras de un usuario")
    @GetMapping("/usuarios/{usuarioId}/bitacora")
    public List<Map<String, Object>> bitacoraUsuario(
            @PathVariable String usuarioId,
            @RequestParam(defaultValue = "100") int limite
    ) {
        return gateway.bitacoraUsuario(usuarioId, Math.min(Math.max(limite, 1), 5000));
    }

    @Operation(summary = "Métricas minuto a minuto de un evento en un día")
    @GetMapping("/eventos/{eventoId}/metricas")
    public List<Map<String, Object>> metricas(
            @PathVariable String eventoId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dia
    ) {
        LocalDate fecha = dia != null ? dia : LocalDate.now(gateway.zonaHoraria());
        return porMinuto(gateway.metricasPorMinuto(eventoId, fecha));
    }

    // ---------------------------------------------------------------- cálculos

    private Map<String, Long> sumar(List<Map<String, Object>> filas) {
        Map<String, Long> total = new LinkedHashMap<>();
        for (String c : CassandraGateway.CONTADORES) {
            total.put(c, 0L);
        }
        for (Map<String, Object> fila : filas) {
            for (String c : CassandraGateway.CONTADORES) {
                total.merge(c, ((Number) fila.getOrDefault(c, 0L)).longValue(), Long::sum);
            }
        }
        return total;
    }

    private Map<String, Object> indicadores(Map<String, Long> t) {
        long reservasOk = t.get("reservas_ok");
        long rechazadas = t.get("reservas_rechazadas");
        long intentos = reservasOk + rechazadas;
        long vendidas = t.get("entradas_emitidas");
        long pagosAprobados = t.get("pagos_aprobados");
        long pagosRechazados = t.get("pagos_rechazados");

        Map<String, Object> i = new LinkedHashMap<>();
        i.put("recaudado", BigDecimal.valueOf(t.get("recaudado_centimos"), 2));
        i.put("tasaRechazoReservas", porcentaje(rechazadas, intentos));
        i.put("tasaConversion", porcentaje(vendidas, reservasOk));
        i.put("tasaAprobacionPagos", porcentaje(pagosAprobados, pagosAprobados + pagosRechazados));
        i.put("ticketPromedio", vendidas == 0
                ? BigDecimal.ZERO
                : BigDecimal.valueOf(t.get("recaudado_centimos"), 2)
                    .divide(BigDecimal.valueOf(vendidas), 2, java.math.RoundingMode.HALF_UP));
        return i;
    }

    private static double porcentaje(long parte, long total) {
        return total == 0 ? 0.0 : Math.round(parte * 1000.0 / total) / 10.0;
    }

    /** Agrupa las filas (minuto, zona) en una serie por minuto con todas las zonas sumadas. */
    private List<Map<String, Object>> porMinuto(List<Map<String, Object>> filas) {
        TreeMap<Instant, Map<String, Object>> serie = new TreeMap<>();
        for (Map<String, Object> fila : filas) {
            Instant minuto = (Instant) fila.get("minuto");
            Map<String, Object> punto = serie.computeIfAbsent(minuto, m -> {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("minuto", m);
                for (String c : CassandraGateway.CONTADORES) {
                    p.put(c, 0L);
                }
                return p;
            });
            for (String c : CassandraGateway.CONTADORES) {
                punto.put(c, (Long) punto.get(c) + ((Number) fila.getOrDefault(c, 0L)).longValue());
            }
        }
        return new ArrayList<>(serie.values());
    }

    /** Usuarios con más intentos rechazados en el día: posibles bots o revendedores. */
    private List<Map<String, Object>> usuariosConMasRechazos(List<Map<String, Object>> bitacora) {
        Map<String, Long> conteo = new HashMap<>();
        for (Map<String, Object> fila : bitacora) {
            Object tipo = fila.get("tipo");
            Object usuario = fila.get("usuarioId");
            if (usuario != null && (TipoEventoCompra.RESERVA_RECHAZADA.name().equals(tipo)
                    || TipoEventoCompra.ORDEN_RECHAZADA.name().equals(tipo))) {
                conteo.merge(usuario.toString(), 1L, Long::sum);
            }
        }
        return conteo.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder()))
                .limit(10)
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("usuarioId", e.getKey());
                    m.put("rechazos", e.getValue());
                    return m;
                })
                .toList();
    }
}
