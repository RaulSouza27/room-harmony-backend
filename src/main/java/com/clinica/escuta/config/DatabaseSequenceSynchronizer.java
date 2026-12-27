package com.clinica.escuta.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class DatabaseSequenceSynchronizer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DatabaseSequenceSynchronizer.class);

    private static final List<String> TABLES_WITH_ID_SEQUENCE = List.of(
            "professions",
            "units",
            "rooms",
            "users",
            "reservations",
            "holidays",
            "audit_logs",
            "complaints",
            "credit_packages",
            "credit_transactions"
    );

    private final JdbcTemplate jdbcTemplate;

    public DatabaseSequenceSynchronizer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        ensureUsersAddressColumnLength();
        ensureRoomsPixKeyColumn();
        for (String table : TABLES_WITH_ID_SEQUENCE) {
            syncSequence(table);
        }
    }

    private void ensureRoomsPixKeyColumn() {
        try {
            jdbcTemplate.execute("ALTER TABLE rooms ADD COLUMN IF NOT EXISTS pix_key VARCHAR(80)");
            Integer currentLength = jdbcTemplate.queryForObject(
                    "SELECT character_maximum_length FROM information_schema.columns " +
                            "WHERE table_schema = current_schema() AND table_name = 'rooms' AND column_name = 'pix_key'",
                    Integer.class
            );
            if (currentLength != null && currentLength < 80) {
                jdbcTemplate.execute("ALTER TABLE rooms ALTER COLUMN pix_key TYPE VARCHAR(80)");
                log.info("Coluna rooms.pix_key atualizada de VARCHAR({}) para VARCHAR(80).", currentLength);
            }
        } catch (Exception e) {
            log.debug("Não foi necessário ajustar a coluna rooms.pix_key: {}", e.getMessage());
        }
    }

    private void ensureUsersAddressColumnLength() {
        try {
            Integer currentLength = jdbcTemplate.queryForObject(
                    "SELECT character_maximum_length FROM information_schema.columns " +
                            "WHERE table_schema = current_schema() AND table_name = 'users' AND column_name = 'address'",
                    Integer.class
            );
            if (currentLength != null && currentLength < 150) {
                jdbcTemplate.execute("ALTER TABLE users ALTER COLUMN address TYPE VARCHAR(150)");
                log.info("Coluna users.address atualizada de VARCHAR({}) para VARCHAR(150).", currentLength);
            }
        } catch (Exception e) {
            log.debug("Não foi necessário ajustar o tamanho da coluna users.address: {}", e.getMessage());
        }
    }

    public void syncSequence(String tableName) {
        if (!TABLES_WITH_ID_SEQUENCE.contains(tableName)) {
            return;
        }
        try {
            String sql = String.format(
                    "SELECT setval(pg_get_serial_sequence('%s', 'id'), COALESCE((SELECT MAX(id) FROM %s), 0) + 1, false)",
                    tableName,
                    tableName
            );
            jdbcTemplate.queryForObject(sql, Long.class);
            log.debug("Sequência de ID sincronizada para a tabela: {}", tableName);
        } catch (Exception e) {
            // Ignora silenciosamente em bancos de teste (ex: H2) ou tabelas sem sequência serial
            log.debug("Não foi necessário sincronizar sequência para {}: {}", tableName, e.getMessage());
        }
    }
}

