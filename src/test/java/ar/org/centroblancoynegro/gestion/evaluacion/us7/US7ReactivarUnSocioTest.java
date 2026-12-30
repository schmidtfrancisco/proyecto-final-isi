package ar.org.centroblancoynegro.gestion.evaluacion.us7;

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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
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
 * Tests ocultos de la US-7 · Reactivar un socio dado de baja.
 *
 * Son de caja negra: socios, historial, inscripciones, débito y cargos se
 * cargan con SQL directo, la reactivación se pide por HTTP y después se mira
 * la base.
 *
 * Datos base: la categoría Activo, que cobra inscripción, con el concepto de
 * inscripción configurado en el club ($5.000) y el período del mes en curso
 * abierto; el socio Martín Gómez (N° 1078, alta 01/03/2020), dado de baja el
 * 30/06/2025, con su entrada de baja en el historial.
 *
 * Que la acción no se ofrezca a un socio activo ni a otros roles, el aviso de
 * que las inscripciones no vuelven y el de la categoría van en la lista de
 * verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-7 · Reactivar un socio dado de baja")
class US7ReactivarUnSocioTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final LocalDate JOINED = LocalDate.of(2020, 3, 1);

    private static final LocalDate LEFT = LocalDate.of(2025, 6, 30);

    private static final String BLOCK = "ck_us7_falla";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long account;

    long category;

    long enrollmentConcept;

    long period;

    long gomez;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (historial, inscripciones, débito, cargos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, members, member_categories, member_status_changes, "
                + "disciplines, discipline_groups, enrollments, accounts, billable_concepts, billing_periods, charges, "
                + "payment_methods, debit_mandates, debit_mandate_members RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = jdbc.queryForObject("SELECT id FROM users WHERE email = 'secretaria@gmail.com'", Long.class);
        staff = loggedIn("secretaria@gmail.com");

        account = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, "
                + "is_active) VALUES ('4.1.3.01.001', 'Inscripciones', 'INCOME', true, true) RETURNING id",
                Long.class);
        enrollmentConcept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, "
                + "income_account_id) VALUES ('OTHER', 'INSCRIPCION', 'Inscripción', ?) RETURNING id", Long.class,
                account);
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, 5000, DATE '2025-01-01')",
                enrollmentConcept);
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name, enrollment_concept_id) "
                + "VALUES (1, 'Centro Blanco y Negro', ?) ON CONFLICT (id) DO UPDATE "
                + "SET club_name = 'Centro Blanco y Negro', enrollment_concept_id = EXCLUDED.enrollment_concept_id",
                enrollmentConcept);
        category = jdbc.queryForObject("INSERT INTO member_categories (name, charges_enrollment, is_active) "
                + "VALUES ('Activo', true, true) RETURNING id", Long.class);
        period = jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) "
                + "RETURNING id", Long.class, today.getYear(), today.getMonthValue(),
                Date.valueOf(today.withDayOfMonth(10)));

        gomez = inactiveMember("Martín", "Gómez", 1078, category, false);
    }

    @AfterEach
    void dropBlock() {
        jdbc.execute("ALTER TABLE member_status_changes DROP CONSTRAINT IF EXISTS " + BLOCK);
    }

    // ------------------------------------------------------------------
    //  Reactivación
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Reactivación válida: el socio vuelve a estar activo y sin fecha de baja; la respuesta es su ficha así")
    void reactivacionValida() {
        HttpResponse<String> response = reactivate(staff, gomez, "Vuelve al club después de mudarse");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.id")).longValue()).isEqualTo(gomez);
        assertThat((String) JsonPath.read(response.body(), "$.status")).isEqualTo("ACTIVE");
        Object leftOn = JsonPath.read(response.body(), "$.leftOn");
        assertThat(leftOn).isNull();
        Map<String, Object> row = memberRow(gomez);
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(row.get("left_on")).isNull();
    }

    @Test
    @DisplayName("Conserva su número de socio: mismo socio, mismo número y misma fecha de alta; no se crea otro")
    void conservaSuNumero() {
        assertThat(reactivate(staff, gomez, "Vuelve al club").statusCode()).isEqualTo(200);

        Map<String, Object> row = memberRow(gomez);
        assertThat(((Number) row.get("member_number")).intValue()).isEqualTo(1078);
        assertThat(row.get("joined_on").toString()).isEqualTo(JOINED.toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM members", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("Registro del cambio: queda una entrada ACTIVE con el motivo, el momento y quién la hizo")
    void registroDelCambio() {
        Instant before = Instant.now().minusSeconds(5);

        assertThat(reactivate(staff, gomez, "Vuelve al club después de mudarse").statusCode()).isEqualTo(200);

        List<Map<String, Object>> rows = statusChanges(gomez);
        Map<String, Object> last = rows.get(rows.size() - 1);
        assertThat(last).containsEntry("status", "ACTIVE").containsEntry("reason", "Vuelve al club después de mudarse");
        assertThat(((Number) last.get("changed_by_user_id")).longValue()).isEqualTo(staffUser);
        Instant at = ((Timestamp) last.get("created_at")).toInstant();
        assertThat(Duration.between(before, at).toSeconds()).isBetween(0L, 120L);
    }

    @Test
    @DisplayName("No pisa lo anterior: el historial suma una entrada y la de la baja queda intacta")
    void noPisaLoAnterior() {
        List<Map<String, Object>> before = statusChanges(gomez);

        assertThat(reactivate(staff, gomez, "Vuelve al club").statusCode()).isEqualTo(200);

        List<Map<String, Object>> after = statusChanges(gomez);
        assertThat(after).hasSize(before.size() + 1);
        assertThat(after.subList(0, before.size())).isEqualTo(before);
    }

    @Test
    @DisplayName("Socio ya activo: responde MEMBER_ALREADY_ACTIVE y no registra nada")
    void socioYaActivo() {
        long active = jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on) VALUES (?, 1079, ?, 'ACTIVE', ?) RETURNING id", Long.class, person("Lucía", "Pereyra"),
                category, Date.valueOf(JOINED));

        HttpResponse<String> response = reactivate(staff, active, "Vuelve al club");

        Errors.verify(response, 409, "MEMBER_ALREADY_ACTIVE");
        assertThat(statusChanges(active)).isEmpty();
        assertThat(memberRow(active).get("status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("Sin cargos: reactivar a un socio de una categoría que cobra inscripción no le genera ningún cargo")
    void sinCargos() {
        assertThat(reactivate(staff, gomez, "Vuelve al club").statusCode()).isEqualTo(200);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM charges", Integer.class)).isZero();
    }

    @Test
    @DisplayName("Motivo obligatorio: sin motivo, vacío, en blanco o de más de 200 caracteres responde VALIDATION_ERROR en reason y sigue inactivo")
    void motivoObligatorio() {
        for (String reason : new String[] {null, "", "   ", "a".repeat(201)}) {
            HttpResponse<String> response = reactivate(staff, gomez, reason);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).as(String.valueOf(reason)).contains("reason");
        }
        assertThat(memberRow(gomez).get("status")).isEqualTo("INACTIVE");
        assertThat(statusChanges(gomez)).hasSize(1);

        assertThat(reactivate(staff, gomez, "a".repeat(200)).statusCode()).isEqualTo(200);
    }

    // ------------------------------------------------------------------
    //  Lo que no vuelve y lo que sigue
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Las inscripciones no vuelven: las cerradas con la baja siguen cerradas y no se crea ninguna")
    void lasInscripcionesNoVuelven() {
        long discipline = jdbc.queryForObject("INSERT INTO disciplines (name, icon, color_hex, is_active) "
                + "VALUES ('Natación', 'tabler:swimming', '#1D4ED8', true) RETURNING id", Long.class);
        long group = jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, capacity, is_active) "
                + "VALUES (?, 'Escuela juvenil', 20, true) RETURNING id", Long.class, discipline);
        long enrollment = jdbc.queryForObject("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, "
                + "ended_on) VALUES (?, ?, DATE '2024-03-05', ?) RETURNING id", Long.class, gomez, group,
                Date.valueOf(LEFT));

        assertThat(reactivate(staff, gomez, "Vuelve al club").statusCode()).isEqualTo(200);

        assertThat(jdbc.queryForObject("SELECT ended_on FROM enrollments WHERE id = ?", Date.class, enrollment)
                .toLocalDate()).isEqualTo(LEFT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM enrollments WHERE member_id = ?", Integer.class, gomez))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("No vuelve al débito: la cobertura cerrada con la baja sigue cerrada y no se agrega otra")
    void noVuelveAlDebito() {
        long payer = person("Laura", "Gómez");
        long method = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, is_active) "
                + "VALUES ('DEBIT', 'Débito en cuenta', 'BANK', true) RETURNING id", Long.class);
        long mandate = jdbc.queryForObject("INSERT INTO debit_mandates (payer_person_id, payment_method_id, cbu, "
                + "authorized_on) VALUES (?, ?, '0110599520000001234567', DATE '2024-01-10') RETURNING id", Long.class,
                payer, method);
        long covered = jdbc.queryForObject("INSERT INTO debit_mandate_members (debit_mandate_id, member_id, added_on, "
                + "removed_on) VALUES (?, ?, DATE '2024-01-10', ?) RETURNING id", Long.class, mandate, gomez,
                Date.valueOf(LEFT));

        assertThat(reactivate(staff, gomez, "Vuelve al club").statusCode()).isEqualTo(200);

        assertThat(jdbc.queryForObject("SELECT removed_on FROM debit_mandate_members WHERE id = ?", Date.class,
                covered).toLocalDate()).isEqualTo(LEFT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM debit_mandate_members WHERE member_id = ? "
                + "AND removed_on IS NULL", Integer.class, gomez)).isZero();
    }

    @Test
    @DisplayName("La deuda pendiente sigue: el cargo pendiente de antes de la baja sigue pendiente y con su importe")
    void laDeudaPendienteSigue() {
        long charge = charge(gomez, enrollmentConcept, "Varios de junio", "18000");
        Map<String, Object> before = chargeRow(charge);

        assertThat(reactivate(staff, gomez, "Vuelve al club").statusCode()).isEqualTo(200);

        assertThat(chargeRow(charge)).isEqualTo(before).containsEntry("status", "PENDING");
    }

    @Test
    @DisplayName("Categoría al reactivar: conserva su categoría y la marca de fijada a mano, aunque la categoría esté desactivada")
    void categoriaAlReactivar() {
        long becado = jdbc.queryForObject("INSERT INTO member_categories (name, min_age, max_age, is_active) "
                + "VALUES ('Becado', 6, 11, false) RETURNING id", Long.class);
        long fixed = inactiveMember("Carlos", "Díaz", 1088, becado, true);

        HttpResponse<String> automatic = reactivate(staff, gomez, "Vuelve al club");
        HttpResponse<String> withInactive = reactivate(staff, fixed, "Vuelve al club");

        assertThat(automatic.statusCode()).as(automatic.body()).isEqualTo(200);
        assertThat(withInactive.statusCode()).as(withInactive.body()).isEqualTo(200);
        Map<String, Object> gomezRow = memberRow(gomez);
        assertThat(((Number) gomezRow.get("member_category_id")).longValue()).isEqualTo(category);
        assertThat(gomezRow.get("category_overridden")).isEqualTo(false);
        Map<String, Object> fixedRow = memberRow(fixed);
        assertThat(((Number) fixedRow.get("member_category_id")).longValue()).isEqualTo(becado);
        assertThat(fixedRow.get("category_overridden")).isEqualTo(true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member_category_changes", Integer.class)).isZero();
    }

    @Test
    @DisplayName("No se cobra inscripción dos veces: con un cargo de inscripción ya registrado, no se le genera otro")
    void noSeCobraInscripcionDosVeces() {
        charge(gomez, enrollmentConcept, "Inscripción", "5000");

        assertThat(reactivate(staff, gomez, "Vuelve al club").statusCode()).isEqualTo(200);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM charges WHERE member_id = ? AND concept_id = ?",
                Integer.class, gomez, enrollmentConcept)).isEqualTo(1);
    }

    @Test
    @DisplayName("Atomicidad: si falla el registro del cambio, el socio sigue inactivo con su fecha de baja")
    void atomicidad() {
        jdbc.execute("ALTER TABLE member_status_changes ADD CONSTRAINT " + BLOCK + " CHECK (false) NOT VALID");

        HttpResponse<String> response = reactivate(staff, gomez, "Vuelve al club");

        assertThat(response.statusCode()).as(response.body()).isNotEqualTo(200);
        Map<String, Object> row = memberRow(gomez);
        assertThat(row.get("status")).isEqualTo("INACTIVE");
        assertThat(row.get("left_on").toString()).isEqualTo(LEFT.toString());
    }

    @Test
    @DisplayName("Permisos: el contador recibe FORBIDDEN y el socio sigue inactivo; el administrador sí puede")
    void permisos() {
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(reactivate(loggedIn("contador@gmail.com"), gomez, "Vuelve al club"), 403, "FORBIDDEN");
        assertThat(memberRow(gomez).get("status")).isEqualTo("INACTIVE");

        HttpResponse<String> admin = reactivate(loggedIn("admin@gmail.com"), gomez, "Vuelve al club");
        assertThat(admin.statusCode()).as(admin.body()).isEqualTo(200);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Socio inexistente: responde 404 MEMBER_NOT_FOUND")
    void socioInexistente() {
        Errors.verify(reactivate(staff, 9999, "Vuelve al club"), 404, "MEMBER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y el socio sigue inactivo")
    void sinSesion() {
        Errors.verify(reactivate(new Client(port), gomez, "Vuelve al club"), 401, "UNAUTHENTICATED");
        assertThat(memberRow(gomez).get("status")).isEqualTo("INACTIVE");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static HttpResponse<String> reactivate(Client client, long member, String reason) {
        String body = reason == null ? "{\"reason\": null}"
                : "{\"reason\": \"" + reason.replace("\"", "\\\"") + "\"}";
        return client.post("/api/members/" + member + "/reactivate", body);
    }

    @SuppressWarnings("unchecked")
    private static List<String> fields(HttpResponse<String> response) {
        return (List<String>) JsonPath.read(response.body(), "$.details.fields");
    }

    private long person(String firstName, String lastName) {
        return jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) "
                + "VALUES (?, ?, DATE '1990-01-01') RETURNING id", Long.class, firstName, lastName);
    }

    /** Un socio dado de baja el 30/06/2025, con su entrada de baja en el historial. */
    private long inactiveMember(String firstName, String lastName, int number, long category, boolean overridden) {
        long id = jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, "
                + "category_overridden, status, joined_on, left_on) VALUES (?, ?, ?, ?, 'INACTIVE', ?, ?) "
                + "RETURNING id", Long.class, person(firstName, lastName), number, category, overridden,
                Date.valueOf(JOINED), Date.valueOf(LEFT));
        jdbc.update("INSERT INTO member_status_changes (member_id, status, reason, changed_by_user_id, created_at) "
                + "VALUES (?, 'INACTIVE', 'Se mudó de ciudad', ?, TIMESTAMPTZ '2025-06-30 10:00:00-03')", id,
                staffUser);
        return id;
    }

    private long charge(long member, long concept, String description, String amount) {
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, "
                + "charge_type, concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'OTHER', ?, ?, ?, ?, 'PENDING') RETURNING id", Long.class, period, member, person,
                concept, description, new BigDecimal(amount), account);
    }

    private Map<String, Object> memberRow(long member) {
        return jdbc.queryForMap("SELECT status::text AS status, left_on, member_number, joined_on, member_category_id, "
                + "category_overridden FROM members WHERE id = ?", member);
    }

    private Map<String, Object> chargeRow(long charge) {
        return jdbc.queryForMap("SELECT status::text AS status, amount, description, concept_id FROM charges "
                + "WHERE id = ?", charge);
    }

    private List<Map<String, Object>> statusChanges(long member) {
        return jdbc.queryForList("SELECT id, status::text AS status, reason, changed_by_user_id, created_at "
                + "FROM member_status_changes WHERE member_id = ? ORDER BY id", member);
    }
}
