package com.ticketfastevents.api.cassandra;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Verificación pública de la conexión a Cassandra. Complementa /api/health/conexiones
 * (MongoDB y Redis) sin modificar ese controlador.
 */
@Tag(name = "0. Diagnóstico y Salud")
@RestController
public class CassandraHealthController {

    private final ObjectProvider<CassandraGateway> gateway;

    public CassandraHealthController(ObjectProvider<CassandraGateway> gateway) {
        this.gateway = gateway;
    }

    @Operation(summary = "Comprobar conexión a Cassandra (Público)")
    @GetMapping("/api/health/cassandra")
    public Map<String, String> comprobar() {
        CassandraGateway g = gateway.getIfAvailable();
        if (g == null) {
            return Map.of("cassandra", "deshabilitado (CASSANDRA_ENABLED=false)");
        }
        return Map.of("cassandra", g.ping() ? "conectado" : "error de conexión");
    }
}
