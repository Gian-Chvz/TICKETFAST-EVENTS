package com.ticketfastevents.api.cassandra;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.CqlSessionBuilder;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.uuid.Uuids;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Único punto de acceso a Cassandra. Crea las tablas si no existen, escribe la
 * bitácora y los contadores, y ofrece las consultas del dashboard.
 * Si Cassandra no responde, registra un aviso y reintenta más tarde sin romper la app.
 */
@Component
@ConditionalOnProperty(prefix = "ticketfast.cassandra", name = "enabled", havingValue = "true")
public class CassandraGateway {

    private static final Logger log = LoggerFactory.getLogger(CassandraGateway.class);
    private static final long ESPERA_REINTENTO_MS = 60_000;

    /** Columnas contador, en el mismo orden en ambas tablas de métricas. */
    public static final List<String> CONTADORES = List.of(
            "reservas_ok", "reservas_rechazadas", "reservas_liberadas",
            "ordenes_creadas", "ordenes_rechazadas",
            "pagos_aprobados", "pagos_rechazados", "pagos_fallidos", "pagos_reintentos",
            "entradas_emitidas", "recaudado_centimos"
    );

    private final String keyspace;
    private final String secureBundle;
    private final String token;
    private final String host;
    private final int port;
    private final String datacenter;
    private final ZoneId zona;

    private volatile CqlSession session;
    private volatile long ultimoIntento = 0;

    private PreparedStatement insertarPorEvento;
    private PreparedStatement insertarPorUsuario;
    private PreparedStatement sumarPorMinuto;
    private PreparedStatement sumarPorEvento;
    private PreparedStatement leerBitacoraEvento;
    private PreparedStatement leerBitacoraUsuario;
    private PreparedStatement leerPorMinuto;
    private PreparedStatement leerTotales;

    public CassandraGateway(
            @Value("${ticketfast.cassandra.keyspace:ticketfast}") String keyspace,
            @Value("${ticketfast.cassandra.secure-bundle:}") String secureBundle,
            @Value("${ticketfast.cassandra.token:}") String token,
            @Value("${ticketfast.cassandra.host:127.0.0.1}") String host,
            @Value("${ticketfast.cassandra.port:9042}") int port,
            @Value("${ticketfast.cassandra.datacenter:datacenter1}") String datacenter,
            @Value("${ticketfast.cassandra.zona-horaria:America/Lima}") String zonaHoraria
    ) {
        this.keyspace = keyspace;
        this.secureBundle = secureBundle;
        this.token = token;
        this.host = host;
        this.port = port;
        this.datacenter = datacenter;
        this.zona = ZoneId.of(zonaHoraria);
    }

    // ------------------------------------------------------------------ conexión

    @PostConstruct
    public void iniciar() {
        conectar();
    }

    @PreDestroy
    public void cerrar() {
        if (session != null) {
            session.close();
        }
    }

    private synchronized boolean conectar() {
        if (session != null) {
            return true;
        }
        long ahora = System.currentTimeMillis();
        if (ahora - ultimoIntento < ESPERA_REINTENTO_MS && ultimoIntento != 0) {
            return false;
        }
        ultimoIntento = ahora;
        try {
            CqlSessionBuilder builder = CqlSession.builder();
            boolean esAstra = secureBundle != null && !secureBundle.isBlank();
            if (esAstra) {
                builder.withCloudSecureConnectBundle(Paths.get(secureBundle))
                        .withAuthCredentials("token", token);
            } else {
                builder.addContactPoint(new InetSocketAddress(host, port))
                        .withLocalDatacenter(datacenter);
            }
            CqlSession nueva = builder.build();
            crearEsquema(nueva, esAstra);
            prepararSentencias(nueva);
            session = nueva;
            log.info("Cassandra conectada (keyspace '{}', modo {})", keyspace, esAstra ? "Astra DB" : "local");
            return true;
        } catch (Exception e) {
            log.warn("No se pudo conectar a Cassandra; la venta sigue funcionando sin analítica. Motivo: {}", e.getMessage());
            return false;
        }
    }

    public boolean disponible() {
        return session != null || conectar();
    }

    public boolean ping() {
        if (!disponible()) {
            return false;
        }
        try {
            session.execute("SELECT release_version FROM system.local");
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void crearEsquema(CqlSession s, boolean esAstra) {
        if (!esAstra) {
            // En Astra DB el keyspace se crea desde el portal (CREATE KEYSPACE no está permitido).
            s.execute("CREATE KEYSPACE IF NOT EXISTS " + keyspace
                    + " WITH replication = {'class': 'SimpleStrategy', 'replication_factor': 1}");
        }

        s.execute("CREATE TABLE IF NOT EXISTS " + keyspace + ".eventos_compra_por_evento ("
                + " evento_id text, dia date, ocurrido_en timeuuid,"
                + " tipo text, usuario_id text, zona text, asiento text,"
                + " orden_id text, monto decimal, detalle text,"
                + " PRIMARY KEY ((evento_id, dia), ocurrido_en)"
                + ") WITH CLUSTERING ORDER BY (ocurrido_en DESC)");

        s.execute("CREATE TABLE IF NOT EXISTS " + keyspace + ".eventos_compra_por_usuario ("
                + " usuario_id text, ocurrido_en timeuuid,"
                + " tipo text, evento_id text, zona text, asiento text,"
                + " orden_id text, monto decimal, detalle text,"
                + " PRIMARY KEY ((usuario_id), ocurrido_en)"
                + ") WITH CLUSTERING ORDER BY (ocurrido_en DESC)");

        String columnasContador = String.join(" counter, ", CONTADORES) + " counter";

        s.execute("CREATE TABLE IF NOT EXISTS " + keyspace + ".metricas_por_minuto ("
                + " evento_id text, dia date, minuto timestamp, zona text, "
                + columnasContador + ","
                + " PRIMARY KEY ((evento_id, dia), minuto, zona))");

        s.execute("CREATE TABLE IF NOT EXISTS " + keyspace + ".metricas_por_evento ("
                + " evento_id text, zona text, "
                + columnasContador + ","
                + " PRIMARY KEY ((evento_id), zona))");
    }

    private void prepararSentencias(CqlSession s) {
        insertarPorEvento = s.prepare("INSERT INTO " + keyspace + ".eventos_compra_por_evento"
                + " (evento_id, dia, ocurrido_en, tipo, usuario_id, zona, asiento, orden_id, monto, detalle)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");

        insertarPorUsuario = s.prepare("INSERT INTO " + keyspace + ".eventos_compra_por_usuario"
                + " (usuario_id, ocurrido_en, tipo, evento_id, zona, asiento, orden_id, monto, detalle)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)");

        StringBuilder sumas = new StringBuilder();
        for (String c : CONTADORES) {
            if (!sumas.isEmpty()) {
                sumas.append(", ");
            }
            sumas.append(c).append(" = ").append(c).append(" + ?");
        }

        sumarPorMinuto = s.prepare("UPDATE " + keyspace + ".metricas_por_minuto SET " + sumas
                + " WHERE evento_id = ? AND dia = ? AND minuto = ? AND zona = ?");

        sumarPorEvento = s.prepare("UPDATE " + keyspace + ".metricas_por_evento SET " + sumas
                + " WHERE evento_id = ? AND zona = ?");

        leerBitacoraEvento = s.prepare("SELECT * FROM " + keyspace + ".eventos_compra_por_evento"
                + " WHERE evento_id = ? AND dia = ? LIMIT ?");

        leerBitacoraUsuario = s.prepare("SELECT * FROM " + keyspace + ".eventos_compra_por_usuario"
                + " WHERE usuario_id = ? LIMIT ?");

        leerPorMinuto = s.prepare("SELECT * FROM " + keyspace + ".metricas_por_minuto"
                + " WHERE evento_id = ? AND dia = ?");

        leerTotales = s.prepare("SELECT * FROM " + keyspace + ".metricas_por_evento WHERE evento_id = ?");
    }

    // ------------------------------------------------------------------ escritura

    public void registrar(EventoCompra e) {
        if (!disponible()) {
            return;
        }
        Instant instante = e.ocurridoEn() != null ? e.ocurridoEn() : Instant.now();
        // timeuuid único: conserva el orden temporal y evita choques entre hechos del mismo milisegundo.
        UUID id = Uuids.timeBased();
        LocalDate dia = instante.atZone(zona).toLocalDate();
        String eventoId = valor(e.eventoId(), "DESCONOCIDO");
        String zonaAsiento = valor(e.zona(), "SIN_ZONA");

        session.execute(insertarPorEvento.bind(
                eventoId, dia, id, e.tipo().name(), e.usuarioId(), e.zona(), e.asiento(),
                e.ordenId(), e.monto(), e.detalle()));

        if (e.usuarioId() != null) {
            session.execute(insertarPorUsuario.bind(
                    e.usuarioId(), id, e.tipo().name(), eventoId, e.zona(), e.asiento(),
                    e.ordenId(), e.monto(), e.detalle()));
        }

        long[] incrementos = incrementosPara(e);
        if (todosCero(incrementos)) {
            return;
        }

        Instant minuto = instante.truncatedTo(ChronoUnit.MINUTES);
        Object[] valoresMinuto = new Object[CONTADORES.size() + 4];
        Object[] valoresEvento = new Object[CONTADORES.size() + 2];
        for (int i = 0; i < incrementos.length; i++) {
            valoresMinuto[i] = incrementos[i];
            valoresEvento[i] = incrementos[i];
        }
        int n = incrementos.length;
        valoresMinuto[n] = eventoId;
        valoresMinuto[n + 1] = dia;
        valoresMinuto[n + 2] = minuto;
        valoresMinuto[n + 3] = zonaAsiento;
        valoresEvento[n] = eventoId;
        valoresEvento[n + 1] = zonaAsiento;

        session.execute(sumarPorMinuto.bind(valoresMinuto));
        session.execute(sumarPorEvento.bind(valoresEvento));
    }

    private long[] incrementosPara(EventoCompra e) {
        long[] v = new long[CONTADORES.size()];
        switch (e.tipo()) {
            case RESERVA_CREADA -> v[0] = 1;
            case RESERVA_RECHAZADA -> v[1] = 1;
            case RESERVA_LIBERADA -> v[2] = 1;
            case ORDEN_CREADA -> v[3] = 1;
            case ORDEN_RECHAZADA -> v[4] = 1;
            case PAGO_APROBADO -> {
                v[5] = 1;
                if (e.monto() != null) {
                    v[10] = e.monto().movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValue();
                }
            }
            case PAGO_RECHAZADO -> v[6] = 1;
            case PAGO_FALLIDO -> v[7] = 1;
            case PAGO_REINTENTO -> v[8] = 1;
            case ENTRADA_EMITIDA -> v[9] = 1;
        }
        return v;
    }

    // ------------------------------------------------------------------ lectura

    public List<Map<String, Object>> bitacoraEvento(String eventoId, LocalDate dia, int limite) {
        List<Map<String, Object>> lista = new ArrayList<>();
        if (!disponible()) {
            return lista;
        }
        for (Row r : session.execute(leerBitacoraEvento.bind(eventoId, dia, limite))) {
            lista.add(filaBitacora(r));
        }
        return lista;
    }

    public List<Map<String, Object>> bitacoraUsuario(String usuarioId, int limite) {
        List<Map<String, Object>> lista = new ArrayList<>();
        if (!disponible()) {
            return lista;
        }
        for (Row r : session.execute(leerBitacoraUsuario.bind(usuarioId, limite))) {
            Map<String, Object> fila = filaBitacora(r);
            fila.put("eventoId", r.getString("evento_id"));
            lista.add(fila);
        }
        return lista;
    }

    /** Filas de metricas_por_minuto del día (una por minuto y zona). */
    public List<Map<String, Object>> metricasPorMinuto(String eventoId, LocalDate dia) {
        List<Map<String, Object>> lista = new ArrayList<>();
        if (!disponible()) {
            return lista;
        }
        for (Row r : session.execute(leerPorMinuto.bind(eventoId, dia))) {
            Map<String, Object> fila = new LinkedHashMap<>();
            fila.put("minuto", r.getInstant("minuto"));
            fila.put("zona", r.getString("zona"));
            agregarContadores(r, fila);
            lista.add(fila);
        }
        return lista;
    }

    /** Totales acumulados del evento por zona. */
    public List<Map<String, Object>> totalesPorZona(String eventoId) {
        List<Map<String, Object>> lista = new ArrayList<>();
        if (!disponible()) {
            return lista;
        }
        for (Row r : session.execute(leerTotales.bind(eventoId))) {
            Map<String, Object> fila = new LinkedHashMap<>();
            fila.put("zona", r.getString("zona"));
            agregarContadores(r, fila);
            lista.add(fila);
        }
        return lista;
    }

    public ZoneId zonaHoraria() {
        return zona;
    }

    // ------------------------------------------------------------------ utilidades

    private Map<String, Object> filaBitacora(Row r) {
        Map<String, Object> fila = new LinkedHashMap<>();
        UUID id = r.getUuid("ocurrido_en");
        fila.put("ocurridoEn", id != null ? Instant.ofEpochMilli(Uuids.unixTimestamp(id)) : null);
        fila.put("tipo", r.getString("tipo"));
        fila.put("usuarioId", r.getString("usuario_id"));
        fila.put("zona", r.getString("zona"));
        fila.put("asiento", r.getString("asiento"));
        fila.put("ordenId", r.getString("orden_id"));
        BigDecimal monto = r.getBigDecimal("monto");
        fila.put("monto", monto);
        fila.put("detalle", r.getString("detalle"));
        return fila;
    }

    private void agregarContadores(Row r, Map<String, Object> fila) {
        for (String c : CONTADORES) {
            fila.put(c, r.getLong(c));
        }
    }

    private static boolean todosCero(long[] v) {
        for (long x : v) {
            if (x != 0) {
                return false;
            }
        }
        return true;
    }

    private static String valor(String v, String porDefecto) {
        return v == null || v.isBlank() ? porDefecto : v;
    }
}
