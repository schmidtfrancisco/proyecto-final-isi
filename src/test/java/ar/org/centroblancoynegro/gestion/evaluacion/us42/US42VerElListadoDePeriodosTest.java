package ar.org.centroblancoynegro.gestion.evaluacion.us42;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-42 · Ver el listado de períodos y su estado.
 *
 * Son de caja negra: los períodos se cargan con SQL directo y se consultan por
 * HTTP. Se usan años fijos (2025 a 2027), porque lo que se prueba es la
 * consulta por año, no el día de hoy.
 *
 * Datos base: 2025 con sus doce meses generados; 2026 con enero a noviembre
 * generados y diciembre sin generar; 2027 abierto a medias, solo con enero,
 * febrero y marzo, sin generar. Vencimiento: el día 10 de cada mes.
 *
 * Qué año se muestra al abrir, el mes en curso señalado, hasta qué año llegan
 * las flechas, el aviso y la acción de un año sin abrir, las acciones de cada
 * período y que el contador no las vea van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-42 · Ver el listado de períodos y su estado")
class US42VerElListadoDePeriodosTest {

    private static final String URL = "/api/billing-periods";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a los períodos (cargos, lotes, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, billing_periods RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");

        for (int month = 1; month <= 12; month++) {
            period(2025, month, true);
            period(2026, month, month <= 11);
        }
        for (int month = 1; month <= 3; month++) {
            period(2027, month, false);
        }
    }

    // ------------------------------------------------------------------
    //  Listado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado del año: trae los doce períodos de enero a diciembre, cada uno con mes, vencimiento y estado")
    void listadoDelAnio() {
        HttpResponse<String> response = staff.get(URL + "?year=2026");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        List<Map<String, Object>> rows = JsonPath.read(response.body(), "$");
        assertThat(rows).hasSize(12);
        for (int i = 0; i < 12; i++) {
            Map<String, Object> row = rows.get(i);
            int month = i + 1;
            assertThat(((Number) row.get("year")).intValue()).isEqualTo(2026);
            assertThat(((Number) row.get("month")).intValue()).as("posición %d", i).isEqualTo(month);
            assertThat(row.get("dueDate")).isEqualTo(LocalDate.of(2026, month, 10).toString());
            assertThat(row.get("status")).isEqualTo(month <= 11 ? "GENERATED" : "OPEN");
            assertThat(((Number) row.get("id")).longValue()).isEqualTo(periodId(2026, month));
        }
    }

    @Test
    @DisplayName("Cambiar de año: cada año trae solo sus períodos")
    void cambiarDeAnio() {
        List<Map<String, Object>> y2025 = JsonPath.read(staff.get(URL + "?year=2025").body(), "$");
        List<Map<String, Object>> y2027 = JsonPath.read(staff.get(URL + "?year=2027").body(), "$");

        assertThat(y2025).hasSize(12).allSatisfy(row -> {
            assertThat(((Number) row.get("year")).intValue()).isEqualTo(2025);
            assertThat(row.get("status")).isEqualTo("GENERATED");
        });
        assertThat(y2027).hasSize(3).allSatisfy(row -> assertThat(((Number) row.get("year")).intValue())
                .isEqualTo(2027));
        assertThat(y2027.stream().map(row -> ((Number) row.get("month")).intValue()).toList()).containsExactly(1, 2, 3);
    }

    @Test
    @DisplayName("Años para elegir: /years trae los años con al menos un período, de menor a mayor, incluido el abierto a medias")
    void aniosParaElegir() {
        HttpResponse<String> response = staff.get(URL + "/years");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((List<Integer>) JsonPath.read(response.body(), "$")).containsExactly(2025, 2026, 2027);
    }

    @Test
    @DisplayName("Años para elegir: sin ningún período, /years viene vacío")
    void aniosParaElegirSinPeriodos() {
        jdbc.execute("TRUNCATE billing_periods RESTART IDENTITY CASCADE");

        HttpResponse<String> response = staff.get(URL + "/years");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(response.body(), "$")).isEmpty();
    }

    @Test
    @DisplayName("Año sin abrir: un año sin períodos responde 200 con la lista vacía")
    void anioSinAbrir() {
        HttpResponse<String> response = staff.get(URL + "?year=2028");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(response.body(), "$")).isEmpty();
    }

    @Test
    @DisplayName("Cuándo se generó: los generados traen generatedAt con el momento guardado; los sin generar, null")
    void cuandoSeGenero() {
        List<Map<String, Object>> rows = JsonPath.read(staff.get(URL + "?year=2026").body(), "$");

        Map<String, Object> november = rows.get(10);
        Instant stored = jdbc.queryForObject("SELECT generated_at FROM billing_periods WHERE year = 2026 "
                + "AND month = 11", Timestamp.class).toInstant();
        assertThat(OffsetDateTime.parse((String) november.get("generatedAt")).toInstant()).isEqualTo(stored);
        assertThat(rows.get(11).get("generatedAt")).isNull();
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Permisos: secretaría, administrador y contador ven el listado y los años; el portero recibe FORBIDDEN")
    void permisos() {
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("portero@gmail.com", PASSWORD_HASH, true, "GATEKEEPER");

        for (String email : new String[] {"admin@gmail.com", "contador@gmail.com"}) {
            Client client = loggedIn(email);
            assertThat(client.get(URL + "?year=2026").statusCode()).as(email).isEqualTo(200);
            assertThat(client.get(URL + "/years").statusCode()).as(email).isEqualTo(200);
        }
        Client gatekeeper = loggedIn("portero@gmail.com");
        Errors.verify(gatekeeper.get(URL + "?year=2026"), 403, "FORBIDDEN");
        Errors.verify(gatekeeper.get(URL + "/years"), 403, "FORBIDDEN");
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Año faltante: el listado sin year responde VALIDATION_ERROR en year")
    void anioFaltante() {
        HttpResponse<String> response = staff.get(URL);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("year");
    }

    @Test
    @DisplayName("Sin sesión: el listado y los años responden 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL + "?year=2026"), 401, "UNAUTHENTICATED");
        Errors.verify(new Client(port).get(URL + "/years"), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private long periodId(int year, int month) {
        return jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class, year,
                month);
    }

    /** Un período con vencimiento el 10; si está generado, el día 1 de su mes a las 9:14 (hora del club). */
    private void period(int year, int month, boolean generated) {
        Timestamp generatedAt = null;
        if (generated) {
            generatedAt = Timestamp.from(OffsetDateTime.parse(String.format("%d-%02d-01T09:14:00-03:00", year, month))
                    .toInstant());
        }
        jdbc.update("INSERT INTO billing_periods (year, month, due_date, status, generated_at) "
                + "VALUES (?, ?, ?, CAST(? AS billing_period_status), ?)", year, month,
                Date.valueOf(LocalDate.of(year, month, 10)), generated ? "GENERATED" : "OPEN", generatedAt);
    }
}
