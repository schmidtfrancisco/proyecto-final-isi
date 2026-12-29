package ar.org.centroblancoynegro.gestion.evaluacion.us50;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-50 · Completar la generación de un período.
 *
 * Son de caja negra: socios, categorías, grupos, conceptos, precios e
 * inscripciones se cargan con SQL directo; la generación y la previa se piden
 * por HTTP y los cargos se leen de la base. Todos trabajan sobre el mes en
 * curso del club (America/Argentina/Buenos_Aires), que primero se genera por
 * HTTP y después se vuelve a generar.
 *
 * Datos base:
 *   Categoría Activo (cuota $15.000).
 *   Vóley · Sub-14, que cobra todos los meses: general $18.000.
 *   Dos socios Activos, Juana Peralta y Pedro Gómez, inscriptos en Sub-14.
 *
 * El aviso de período ya generado y que no se ofrezca el botón cuando no hay
 * nada pendiente van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-50 · Completar la generación de un período")
class US50CompletarLaGeneracionDeUnPeriodoTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    YearMonth thisMonth;

    long categoryAccount;

    long groupAccount;

    long activo;

    long activoFee;

    long sub14;

    long general;

    long peralta;

    long gomez;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, conceptos, inscripciones, cargos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, "
                + "billable_concepts, billing_periods RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        thisMonth = YearMonth.from(today);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        nextMemberNumber = 5000;

        for (int offset = -1; offset <= 1; offset++) {
            YearMonth ym = thisMonth.plusMonths(offset);
            jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?)",
                    ym.getYear(), ym.getMonthValue(), Date.valueOf(ym.atDay(10)));
        }

        categoryAccount = createAccount("4.1.1.01.001", "Cuotas sociales");
        groupAccount = createAccount("4.1.2.04.001", "Vóley");

        activo = jdbc.queryForObject("INSERT INTO member_categories (name, min_age, is_active, income_account_id) "
                + "VALUES ('Activo', 18, true, ?) RETURNING id", Long.class, categoryAccount);
        activoFee = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                + "VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, activo);
        price(activoFee, "15000", today.minusYears(1));

        long volley = jdbc.queryForObject("INSERT INTO disciplines (name, icon, color_hex, is_active) "
                + "VALUES ('Vóley', 'tabler:ball-volleyball', '#1D4ED8', true) RETURNING id", Long.class);
        sub14 = jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, is_active, income_account_id) "
                + "VALUES (?, 'Sub-14', true, ?) RETURNING id", Long.class, volley, groupAccount);
        for (int month : IntStream.rangeClosed(1, 12).boxed().toList()) {
            jdbc.update("INSERT INTO group_billing_months (discipline_group_id, month) VALUES (?, ?)", sub14, month);
        }
        general = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default, "
                + "is_active) VALUES ('ACTIVITY', ?, true, true) RETURNING id", Long.class, sub14);
        price(general, "18000", today.minusYears(1));

        peralta = adult("Juana", "Peralta");
        gomez = adult("Pedro", "Gómez");
        enroll(peralta, sub14);
        enroll(gomez, sub14);
    }

    // ------------------------------------------------------------------
    //  Sin cambios no se emite nada
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sin cambios no se emite nada: volver a generar responde 200 con 0 cargos por $0 y no agrega ninguno")
    void sinCambiosNoSeEmiteNada() {
        firstGeneration();
        List<Map<String, Object>> before = allCharges();

        HttpResponse<String> response = generate();

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.issued")).intValue()).isZero();
        assertThat(totalAmount(response)).isEqualByComparingTo("0");
        assertThat(allCharges()).isEqualTo(before);
    }

    @Test
    @DisplayName("Sin cambios no se emite nada: generar tres veces seguidas deja los mismos cuatro cargos")
    void variasVecesSeguidas() {
        firstGeneration();

        assertThat(generate().statusCode()).isEqualTo(200);
        assertThat(generate().statusCode()).isEqualTo(200);

        assertThat(count()).isEqualTo(4);
    }

    // ------------------------------------------------------------------
    //  Se emite solo lo que falta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Se emite solo lo que falta: una inscripción nueva de un socio ya facturado recibe solo su cargo de actividad")
    void inscripcionPosterior() {
        firstGeneration();
        long otherGroup = secondGroup();
        long late = enroll(peralta, otherGroup);

        HttpResponse<String> response = generate();

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.issued")).intValue()).isEqualTo(1);
        assertThat(totalAmount(response)).isEqualByComparingTo("20000");
        assertThat(count()).isEqualTo(5);
        List<Map<String, Object>> peraltaCharges = charges(peralta);
        assertThat(peraltaCharges).hasSize(3);
        assertThat(peraltaCharges.stream().filter(row -> "MEMBERSHIP".equals(row.get("charge_type")))).hasSize(1);
        assertThat(peraltaCharges.stream().filter(row -> row.get("enrollment_id") != null
                && ((Number) row.get("enrollment_id")).longValue() == late)).hasSize(1);
    }

    @Test
    @DisplayName("Se emite solo lo que falta: un socio dado de alta e inscripto después recibe su cuota y su actividad")
    void altaPosterior() {
        firstGeneration();
        long late = adult("Lucía", "Sosa");
        long enrollment = enroll(late, sub14);

        HttpResponse<String> response = generate();

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.issued")).intValue()).isEqualTo(2);
        assertThat(totalAmount(response)).isEqualByComparingTo("33000");
        List<Map<String, Object>> rows = charges(late);
        assertThat(rows).hasSize(2);
        assertThat(rows).anySatisfy(row -> assertThat(row).containsEntry("charge_type", "MEMBERSHIP"));
        assertThat(rows).anySatisfy(row -> assertThat(row.get("enrollment_id")).isNotNull()
                .satisfies(id -> assertThat(((Number) id).longValue()).isEqualTo(enrollment)));
        assertThat(charges(peralta)).hasSize(2);
        assertThat(charges(gomez)).hasSize(2);
    }

    @Test
    @DisplayName("Se emite solo lo que falta: la previa de un período generado cuenta solo los cargos pendientes")
    void laPreviaCuentaSoloLoQueFalta() {
        firstGeneration();
        adult("Lucía", "Sosa");

        HttpResponse<String> response = preview();

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.period.status")).isEqualTo("GENERATED");
        assertThat(((Number) JsonPath.read(response.body(), "$.membership.count")).intValue()).isEqualTo(1);
        assertThat(((Number) JsonPath.read(response.body(), "$.activity.count")).intValue()).isZero();
        assertThat((List<Object>) JsonPath.read(response.body(), "$.concepts")).hasSize(1);
        assertThat(((Number) JsonPath.read(response.body(), "$.alreadyIssuedCount")).intValue()).isEqualTo(4);
        assertThat((Boolean) JsonPath.read(response.body(), "$.readyToGenerate")).isTrue();
    }

    // ------------------------------------------------------------------
    //  Los cargos existentes no cambian
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Los cargos existentes no cambian: con precio y cuenta nuevos, los ya emitidos conservan id, importe, descripción, cuenta y estado")
    void losCargosExistentesNoCambian() {
        firstGeneration();
        List<Map<String, Object>> before = allCharges();
        price(general, "21000", today);
        price(activoFee, "17000", today);
        long newAccount = createAccount("4.1.2.04.002", "Vóley nueva");
        jdbc.update("UPDATE discipline_groups SET income_account_id = ? WHERE id = ?", newAccount, sub14);
        adult("Lucía", "Sosa");

        HttpResponse<String> response = generate();

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        List<Map<String, Object>> after = allCharges();
        assertThat(after).hasSize(5);
        assertThat(after.subList(0, 4)).isEqualTo(before);
    }

    // ------------------------------------------------------------------
    //  La fecha de generación no cambia
    // ------------------------------------------------------------------

    @Test
    @DisplayName("La fecha de generación no cambia: al volver a generar con cargos nuevos, sigue la fecha y hora de la primera vez")
    void laFechaDeGeneracionNoCambia() {
        firstGeneration();
        Instant first = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        jdbc.update("UPDATE billing_periods SET generated_at = ? WHERE id = ?", Timestamp.from(first), periodId());
        adult("Lucía", "Sosa");

        HttpResponse<String> response = generate();

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(OffsetDateTime.parse(JsonPath.read(response.body(), "$.period.generatedAt")).toInstant())
                .isEqualTo(first);
        assertThat((String) JsonPath.read(response.body(), "$.period.status")).isEqualTo("GENERATED");
        assertThat(generatedAt()).isEqualTo(first);
    }

    @Test
    @DisplayName("La fecha de generación no cambia: tampoco al volver a generar sin nada pendiente")
    void laFechaNoCambiaSinNadaPendiente() {
        firstGeneration();
        Instant first = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        jdbc.update("UPDATE billing_periods SET generated_at = ? WHERE id = ?", Timestamp.from(first), periodId());

        HttpResponse<String> response = generate();

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(generatedAt()).isEqualTo(first);
    }

    // ------------------------------------------------------------------
    //  Nada nuevo para emitir
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Nada nuevo para emitir: la previa de un período generado sin pendientes no trae cargos por emitir")
    void nadaNuevoParaEmitir() {
        firstGeneration();

        HttpResponse<String> response = preview();

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.membership.count")).intValue()).isZero();
        assertThat(((Number) JsonPath.read(response.body(), "$.activity.count")).intValue()).isZero();
        assertThat((List<Object>) JsonPath.read(response.body(), "$.concepts")).isEmpty();
        assertThat(((Number) JsonPath.read(response.body(), "$.alreadyIssuedCount")).intValue()).isEqualTo(4);
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private HttpResponse<String> generate() {
        return staff.post("/api/billing-periods/" + thisMonth.getYear() + "/" + thisMonth.getMonthValue()
                + "/generate", "{}");
    }

    private HttpResponse<String> preview() {
        return staff.get("/api/billing-periods/" + thisMonth.getYear() + "/" + thisMonth.getMonthValue()
                + "/preview");
    }

    /** La primera generación del mes: los dos socios base, con su cuota y su actividad. */
    private void firstGeneration() {
        HttpResponse<String> response = generate();
        assertThat(response.statusCode()).as("primera generación: " + response.body()).isEqualTo(200);
        assertThat(count()).isEqualTo(4);
    }

    private static BigDecimal totalAmount(HttpResponse<String> response) {
        Object value = JsonPath.read(response.body(), "$.totalAmount");
        return new BigDecimal(String.valueOf(value));
    }

    private int count() {
        return jdbc.queryForObject("SELECT count(*) FROM charges", Integer.class);
    }

    private long periodId() {
        return jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class,
                thisMonth.getYear(), thisMonth.getMonthValue());
    }

    private Instant generatedAt() {
        Timestamp value = jdbc.queryForObject("SELECT generated_at FROM billing_periods WHERE id = ?",
                Timestamp.class, periodId());
        assertThat(value).as("generated_at del período").isNotNull();
        return value.toInstant();
    }

    private static final String CHARGE_COLUMNS = "id, billing_period_id, member_id, billed_to_person_id, "
            + "charge_type::text AS charge_type, enrollment_id, concept_id, description, amount, income_account_id, "
            + "due_date, status::text AS status, payment_id";

    private List<Map<String, Object>> allCharges() {
        return jdbc.queryForList("SELECT " + CHARGE_COLUMNS + " FROM charges ORDER BY id");
    }

    private List<Map<String, Object>> charges(long memberId) {
        return jdbc.queryForList("SELECT " + CHARGE_COLUMNS + " FROM charges WHERE member_id = ? ORDER BY id",
                memberId);
    }

    private long createAccount(String numberCode, String name) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, 'INCOME', true, true) RETURNING id", Long.class, numberCode, name);
    }

    private void price(long conceptId, String amount, LocalDate validFrom) {
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, ?, ?)",
                conceptId, new BigDecimal(amount), Date.valueOf(validFrom));
    }

    /** Vóley · Sub-16, que cobra todos los meses: general $20.000. */
    private long secondGroup() {
        long volley = jdbc.queryForObject("SELECT discipline_id FROM discipline_groups WHERE id = ?", Long.class, sub14);
        long group = jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, is_active, "
                + "income_account_id) VALUES (?, 'Sub-16', true, ?) RETURNING id", Long.class, volley, groupAccount);
        for (int month = 1; month <= 12; month++) {
            jdbc.update("INSERT INTO group_billing_months (discipline_group_id, month) VALUES (?, ?)", group, month);
        }
        long concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, "
                + "is_default, is_active) VALUES ('ACTIVITY', ?, true, true) RETURNING id", Long.class, group);
        price(concept, "20000", today.minusYears(1));
        return group;
    }

    /** Un socio Activo de 46 años. */
    private long adult(String firstName, String lastName) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) "
                + "VALUES (?, ?, DATE '1980-01-01') RETURNING id", Long.class, firstName, lastName);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on) VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person,
                nextMemberNumber++, activo);
    }

    private long enroll(long memberId, long groupId) {
        return jdbc.queryForObject("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on) "
                + "VALUES (?, ?, ?) RETURNING id", Long.class, memberId, groupId, Date.valueOf(today.minusMonths(2)));
    }
}
