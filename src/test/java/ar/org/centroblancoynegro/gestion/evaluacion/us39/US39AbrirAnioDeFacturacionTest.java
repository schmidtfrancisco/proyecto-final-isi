package ar.org.centroblancoynegro.gestion.evaluacion.us39;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-39 · Abrir año de facturación.
 *
 * Son de caja negra: los períodos y la configuración del club se cargan con SQL
 * directo, el año se abre por HTTP y después se mira la base. Se usan años
 * fijos (2030 en adelante), porque lo que se prueba es la apertura de un año,
 * no el día de hoy.
 *
 * Datos base: la configuración del club con el día de vencimiento 10 y ningún
 * período.
 *
 * El modal, la previa con las fechas, el error del día antes de confirmar y
 * que el listado muestre el año abierto van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-39 · Abrir año de facturación")
class US39AbrirAnioDeFacturacionTest {

    private static final String URL = "/api/billing-periods/years";

    private static final String BLOCK = "ck_us39_falla";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cargos, conceptos, socios, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "billing_periods RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name, payment_due_day) VALUES (1, 'Centro Blanco y Negro', 10) "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro', payment_due_day = 10");
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
    }

    @AfterEach
    void dropBlock() {
        jdbc.execute("ALTER TABLE billing_periods DROP CONSTRAINT IF EXISTS " + BLOCK);
    }

    // ------------------------------------------------------------------
    //  Apertura
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Apertura de un año: quedan creados los doce meses sin generar; 201 con los doce, de enero a diciembre")
    void aperturaDeUnAnio() {
        HttpResponse<String> response = open(staff, 2030, 10);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        List<Map<String, Object>> rows = JsonPath.read(response.body(), "$");
        assertThat(rows).hasSize(12);
        for (int i = 0; i < 12; i++) {
            Map<String, Object> row = rows.get(i);
            assertThat(((Number) row.get("year")).intValue()).isEqualTo(2030);
            assertThat(((Number) row.get("month")).intValue()).isEqualTo(i + 1);
            assertThat(row.get("status")).isEqualTo("OPEN");
            assertThat(row.get("generatedAt")).isNull();
            assertThat(((Number) row.get("id")).longValue()).isEqualTo(periodId(2030, i + 1));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM billing_periods WHERE year = 2030 AND status = 'OPEN' "
                + "AND generated_at IS NULL", Integer.class)).isEqualTo(12);
    }

    @Test
    @DisplayName("Después de abrir: el listado del año trae los doce meses sin generar")
    void despuesDeAbrir() {
        assertThat(open(staff, 2030, 10).statusCode()).isEqualTo(201);

        HttpResponse<String> list = staff.get("/api/billing-periods?year=2030");

        assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
        List<Map<String, Object>> rows = JsonPath.read(list.body(), "$");
        assertThat(rows).hasSize(12).allSatisfy(row -> assertThat(row.get("status")).isEqualTo("OPEN"));
    }

    // ------------------------------------------------------------------
    //  Día de vencimiento
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Día de vencimiento fuera de rango: 0, 29, 31 o sin día responde VALIDATION_ERROR en dueDay y no crea nada")
    void diaFueraDeRango() {
        for (String day : new String[] {"0", "29", "31", "null"}) {
            HttpResponse<String> response = staff.post(URL, "{\"year\": 2030, \"dueDay\": " + day + "}");
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).as(day).contains("dueDay");
        }
        assertThat(countPeriods()).isZero();
    }

    @Test
    @DisplayName("Día de vencimiento fuera de rango: los bordes 1 y 28 se aceptan")
    void diaEnLosBordes() {
        assertThat(open(staff, 2030, 1).statusCode()).isEqualTo(201);
        assertThat(open(staff, 2031, 28).statusCode()).isEqualTo(201);

        assertThat(dueDate(2030, 6)).isEqualTo(LocalDate.of(2030, 6, 1));
        assertThat(dueDate(2031, 6)).isEqualTo(LocalDate.of(2031, 6, 28));
    }

    @Test
    @DisplayName("Día de vencimiento precargado: /due-day trae el día configurado en el club")
    void diaPrecargado() {
        jdbc.update("UPDATE club_settings SET payment_due_day = 7 WHERE id = 1");

        HttpResponse<String> response = staff.get("/api/billing-periods/due-day");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.dueDay")).intValue()).isEqualTo(7);
    }

    @Test
    @DisplayName("Día de vencimiento precargado: el día que se manda manda sobre el configurado, y la configuración no cambia")
    void diaCambiadoAntesDeConfirmar() {
        assertThat(open(staff, 2030, 15).statusCode()).isEqualTo(201);

        assertThat(dueDate(2030, 1)).isEqualTo(LocalDate.of(2030, 1, 15));
        assertThat(jdbc.queryForObject("SELECT payment_due_day FROM club_settings WHERE id = 1", Integer.class))
                .isEqualTo(10);
    }

    @Test
    @DisplayName("Vencimiento de cada mes: cada período vence ese día de su propio mes, febrero incluido")
    void vencimientoDeCadaMes() {
        HttpResponse<String> response = open(staff, 2030, 28);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        List<Map<String, Object>> rows = JsonPath.read(response.body(), "$");
        for (int month = 1; month <= 12; month++) {
            assertThat(rows.get(month - 1).get("dueDate")).isEqualTo(LocalDate.of(2030, month, 28).toString());
            assertThat(dueDate(2030, month)).isEqualTo(LocalDate.of(2030, month, 28));
        }
    }

    @Test
    @DisplayName("El día queda copiado: cambiar después el día configurado no toca los períodos ya creados")
    void elDiaQuedaCopiado() {
        assertThat(open(staff, 2030, 10).statusCode()).isEqualTo(201);

        jdbc.update("UPDATE club_settings SET payment_due_day = 20 WHERE id = 1");

        assertThat(jdbc.queryForList("SELECT due_date FROM billing_periods WHERE year = 2030", Date.class))
                .allSatisfy(date -> assertThat(date.toLocalDate().getDayOfMonth()).isEqualTo(10));
        HttpResponse<String> list = staff.get("/api/billing-periods?year=2030");
        assertThat((String) JsonPath.read(list.body(), "$[4].dueDate")).isEqualTo("2030-05-10");
    }

    // ------------------------------------------------------------------
    //  Años ya abiertos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Año ya abierto: con los doce meses creados responde YEAR_ALREADY_OPEN con el año y no cambia nada")
    void anioYaAbierto() {
        for (int month = 1; month <= 12; month++) {
            period(2030, month, 5, false);
        }
        List<Map<String, Object>> before = periods(2030);

        HttpResponse<String> response = open(staff, 2030, 10);

        Errors.verify(response, 409, "YEAR_ALREADY_OPEN");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.year")).intValue()).isEqualTo(2030);
        assertThat(periods(2030)).isEqualTo(before);
    }

    @Test
    @DisplayName("Año abierto a medias: se crean solo los meses que faltan; la respuesta trae los doce")
    void anioAbiertoAMedias() {
        period(2030, 1, 5, false);
        period(2030, 2, 5, false);
        period(2030, 3, 5, false);

        HttpResponse<String> response = open(staff, 2030, 10);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat((List<Object>) JsonPath.read(response.body(), "$")).hasSize(12);
        assertThat(countPeriods()).isEqualTo(12);
        assertThat(dueDate(2030, 2)).isEqualTo(LocalDate.of(2030, 2, 5));
        assertThat(dueDate(2030, 4)).isEqualTo(LocalDate.of(2030, 4, 10));
        assertThat(dueDate(2030, 12)).isEqualTo(LocalDate.of(2030, 12, 10));
    }

    @Test
    @DisplayName("Los períodos existentes no se tocan: el ya generado conserva id, vencimiento, estado y fecha de generación")
    void losPeriodosExistentesNoSeTocan() {
        period(2030, 1, 5, true);
        period(2030, 2, 5, false);
        List<Map<String, Object>> before = periods(2030);

        HttpResponse<String> response = open(staff, 2030, 10);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        List<Map<String, Object>> after = periods(2030);
        assertThat(after).hasSize(12);
        assertThat(after.subList(0, 2)).isEqualTo(before);
    }

    // ------------------------------------------------------------------
    //  Otros
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Atomicidad: si falla la creación de un mes, no queda ninguno del año")
    void atomicidad() {
        jdbc.execute("ALTER TABLE billing_periods ADD CONSTRAINT " + BLOCK
                + " CHECK (NOT (year = 2031 AND month = 7)) NOT VALID");

        HttpResponse<String> response = open(staff, 2031, 10);

        assertThat(response.statusCode()).as(response.body()).isNotEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM billing_periods WHERE year = 2031", Integer.class))
                .isZero();
    }

    @Test
    @DisplayName("Año fuera de rango: 1999, 2101 o sin año responde VALIDATION_ERROR en year y no crea nada")
    void anioFueraDeRango() {
        for (String year : new String[] {"1999", "2101", "null"}) {
            HttpResponse<String> response = staff.post(URL, "{\"year\": " + year + ", \"dueDay\": 10}");
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).as(year).contains("year");
        }
        assertThat(countPeriods()).isZero();
        assertThat(open(staff, 2000, 10).statusCode()).isEqualTo(201);
        assertThat(open(staff, 2100, 10).statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("Sin cargos: abrir un año no emite ningún cargo, aunque haya socios activos con cuota")
    void sinCargos() {
        long category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active) VALUES ('Activo', true) "
                + "RETURNING id", Long.class);
        long concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, member_category_id, "
                + "is_default) VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, category);
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, ?, DATE '2025-01-01')",
                concept, new BigDecimal("15000"));
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) "
                + "VALUES ('Juana', 'Peralta', DATE '1980-01-01') RETURNING id", Long.class);
        jdbc.update("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                + "VALUES (?, 3901, ?, 'ACTIVE', DATE '2020-01-01')", person, category);

        assertThat(open(staff, 2030, 10).statusCode()).isEqualTo(201);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM charges", Integer.class)).isZero();
    }

    @Test
    @DisplayName("Permisos: el contador recibe FORBIDDEN y no se crea nada; el administrador sí puede")
    void permisos() {
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(open(loggedIn("contador@gmail.com"), 2030, 10), 403, "FORBIDDEN");
        assertThat(countPeriods()).isZero();

        HttpResponse<String> admin = open(loggedIn("admin@gmail.com"), 2030, 10);
        assertThat(admin.statusCode()).as(admin.body()).isEqualTo(201);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sin sesión: abrir y consultar el día responden 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(open(new Client(port), 2030, 10), 401, "UNAUTHENTICATED");
        Errors.verify(new Client(port).get("/api/billing-periods/due-day"), 401, "UNAUTHENTICATED");
        assertThat(countPeriods()).isZero();
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static HttpResponse<String> open(Client client, int year, int dueDay) {
        return client.post(URL, "{\"year\": " + year + ", \"dueDay\": " + dueDay + "}");
    }

    @SuppressWarnings("unchecked")
    private static List<String> fields(HttpResponse<String> response) {
        return (List<String>) JsonPath.read(response.body(), "$.details.fields");
    }

    private int countPeriods() {
        return jdbc.queryForObject("SELECT count(*) FROM billing_periods", Integer.class);
    }

    private long periodId(int year, int month) {
        return jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class, year,
                month);
    }

    private LocalDate dueDate(int year, int month) {
        return jdbc.queryForObject("SELECT due_date FROM billing_periods WHERE year = ? AND month = ?", Date.class,
                year, month).toLocalDate();
    }

    private List<Map<String, Object>> periods(int year) {
        return jdbc.queryForList("SELECT id, year, month, due_date, status::text AS status, generated_at "
                + "FROM billing_periods WHERE year = ? ORDER BY month", year);
    }

    private void period(int year, int month, int dueDay, boolean generated) {
        Timestamp generatedAt = null;
        if (generated) {
            generatedAt = Timestamp.from(OffsetDateTime.parse(String.format("%d-%02d-01T09:14:00-03:00", year, month))
                    .toInstant());
        }
        jdbc.update("INSERT INTO billing_periods (year, month, due_date, status, generated_at) "
                + "VALUES (?, ?, ?, CAST(? AS billing_period_status), ?)", year, month,
                Date.valueOf(LocalDate.of(year, month, dueDay)), generated ? "GENERATED" : "OPEN", generatedAt);
    }
}
