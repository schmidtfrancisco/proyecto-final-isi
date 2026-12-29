package ar.org.centroblancoynegro.gestion.evaluacion.us6;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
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
 * Tests ocultos de la US-6 · Dar de baja un socio.
 *
 * Son de caja negra: el socio, sus inscripciones, su adhesión al débito y sus
 * cargos se cargan con SQL directo, la baja se pide por HTTP y después se mira
 * la base para confirmar qué quedó guardado.
 *
 * Datos base: la categoría Activo; la disciplina Natación con los grupos
 * Escuela juvenil y Pre-competitivo; el socio Martín Gómez (N° 1078), alta el
 * 01/03/2020.
 *
 * La fecha propuesta, el motivo obligatorio en la pantalla, el aviso de las
 * inscripciones que se cierran, el aviso de deuda y que la acción no se ofrezca
 * a un socio inactivo van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-6 · Dar de baja un socio")
class US6DarDeBajaUnSocioTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final LocalDate JOINED = LocalDate.of(2020, 3, 1);

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long category;

    long juvenile;

    long precompetitive;

    long gomez;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (inscripciones, cargos, historial, débito, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, members, member_categories, member_status_changes, "
                + "family_groups, disciplines, discipline_groups, enrollments, accounts, billable_concepts, "
                + "billing_periods, charges, payment_methods, debit_mandates, debit_mandate_members "
                + "RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = jdbc.queryForObject("SELECT id FROM users WHERE email = 'secretaria@gmail.com'", Long.class);
        staff = loggedIn("secretaria@gmail.com");

        category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active) VALUES ('Activo', true) "
                + "RETURNING id", Long.class);
        long swimming = jdbc.queryForObject("INSERT INTO disciplines (name, icon, color_hex, is_active) "
                + "VALUES ('Natación', 'tabler:swimming', '#1D4ED8', true) RETURNING id", Long.class);
        juvenile = group(swimming, "Escuela juvenil");
        precompetitive = group(swimming, "Pre-competitivo");
        gomez = member("Martín", "Gómez", 1078, JOINED);
    }

    // ------------------------------------------------------------------
    //  Baja
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Baja válida: el socio queda inactivo con la fecha de baja, y la respuesta es su ficha así")
    void bajaValida() {
        HttpResponse<String> response = deactivate(staff, gomez, today, "Se mudó de ciudad");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.id")).longValue()).isEqualTo(gomez);
        assertThat((String) JsonPath.read(response.body(), "$.status")).isEqualTo("INACTIVE");
        assertThat((String) JsonPath.read(response.body(), "$.leftOn")).isEqualTo(today.toString());
        Map<String, Object> row = memberRow(gomez);
        assertThat(row.get("status")).isEqualTo("INACTIVE");
        assertThat(row.get("left_on").toString()).isEqualTo(today.toString());
        assertThat(((Number) row.get("member_number")).intValue()).isEqualTo(1078);
    }

    @Test
    @DisplayName("Fecha de la baja: una fecha anterior a hoy se acepta; una posterior responde VALIDATION_ERROR en leftOn y no da de baja")
    void fechaDeLaBaja() {
        long other = member("Lucía", "Pereyra", 1079, JOINED);

        HttpResponse<String> future = deactivate(staff, gomez, today.plusDays(1), "Se mudó de ciudad");
        Errors.verify(future, 400, "VALIDATION_ERROR");
        assertThat(fields(future)).contains("leftOn");
        assertThat(memberRow(gomez).get("status")).isEqualTo("ACTIVE");

        HttpResponse<String> past = deactivate(staff, other, today.minusDays(20), "Avisó hace unos días");
        assertThat(past.statusCode()).as(past.body()).isEqualTo(200);
        assertThat(memberRow(other).get("left_on").toString()).isEqualTo(today.minusDays(20).toString());
    }

    @Test
    @DisplayName("Motivo obligatorio: sin motivo, en blanco o de más de 200 caracteres responde VALIDATION_ERROR en reason; sin fecha, en leftOn")
    void motivoObligatorio() {
        for (String reason : new String[] {null, "", "   ", "a".repeat(201)}) {
            HttpResponse<String> response = deactivate(staff, gomez, today, reason);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).as(String.valueOf(reason)).contains("reason");
        }
        HttpResponse<String> noDate = staff.post(url(gomez), "{\"reason\": \"Se mudó\"}");
        Errors.verify(noDate, 400, "VALIDATION_ERROR");
        assertThat(fields(noDate)).contains("leftOn");

        assertThat(memberRow(gomez).get("status")).isEqualTo("ACTIVE");
        assertThat(statusChanges(gomez)).isEmpty();

        HttpResponse<String> longest = deactivate(staff, gomez, today, "a".repeat(200));
        assertThat(longest.statusCode()).as(longest.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("Registro del cambio: queda una entrada con el estado inactivo, el motivo, el momento y quién la hizo")
    void registroDelCambio() {
        HttpResponse<String> response = deactivate(staff, gomez, today, "Se mudó de ciudad");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        List<Map<String, Object>> changes = statusChanges(gomez);
        assertThat(changes).hasSize(1);
        assertThat(changes.get(0).get("status")).isEqualTo("INACTIVE");
        assertThat(changes.get(0).get("reason")).isEqualTo("Se mudó de ciudad");
        assertThat(((Number) changes.get(0).get("changed_by_user_id")).longValue()).isEqualTo(staffUser);
        assertThat(changes.get(0).get("created_at")).isNotNull();
    }

    // ------------------------------------------------------------------
    //  Inscripciones
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cierre de inscripciones: las activas y las de baja programada quedan cerradas con la fecha de la baja; las ya terminadas no cambian")
    void cierreDeInscripciones() {
        long open = enrollment(gomez, juvenile, LocalDate.of(2025, 8, 12), null);
        long scheduled = enrollment(gomez, precompetitive, LocalDate.of(2024, 3, 5), today.plusMonths(1));
        LocalDate oldEnd = LocalDate.of(2023, 12, 31);
        long ended = enrollment(gomez, juvenile, LocalDate.of(2022, 3, 10), oldEnd);
        LocalDate leftOn = today.minusDays(3);

        HttpResponse<String> response = deactivate(staff, gomez, leftOn, "Se mudó de ciudad");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(endedOn(open)).isEqualTo(leftOn);
        assertThat(endedOn(scheduled)).isEqualTo(leftOn);
        assertThat(endedOn(ended)).isEqualTo(oldEnd);
    }

    @Test
    @DisplayName("Inscripción posterior a la baja: responde ENROLLMENT_AFTER_LEAVE con esa inscripción y no da de baja ni cierra nada")
    void inscripcionPosteriorALaBaja() {
        long older = enrollment(gomez, precompetitive, LocalDate.of(2024, 3, 5), null);
        LocalDate laterStart = today.minusDays(10);
        long later = enrollment(gomez, juvenile, laterStart, null);

        HttpResponse<String> response = deactivate(staff, gomez, today.minusDays(30), "Se mudó de ciudad");

        Errors.verify(response, 409, "ENROLLMENT_AFTER_LEAVE");
        List<Map<String, Object>> enrollments = JsonPath.read(response.body(), "$.details.enrollments");
        assertThat(enrollments).hasSize(1);
        assertThat(((Number) enrollments.get(0).get("id")).longValue()).isEqualTo(later);
        assertThat(enrollments.get(0).get("enrolledOn")).isEqualTo(laterStart.toString());
        assertThat(memberRow(gomez).get("status")).isEqualTo("ACTIVE");
        assertThat(endedOn(older)).isNull();
        assertThat(endedOn(later)).isNull();
    }

    // ------------------------------------------------------------------
    //  Rechazos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Fecha coherente: una baja anterior al alta responde LEFT_BEFORE_JOINED con la fecha de alta; el mismo día del alta se puede")
    void fechaCoherente() {
        HttpResponse<String> response = deactivate(staff, gomez, JOINED.minusDays(1), "Error de alta");

        Errors.verify(response, 409, "LEFT_BEFORE_JOINED");
        assertThat((String) JsonPath.read(response.body(), "$.details.joinedOn")).isEqualTo(JOINED.toString());
        assertThat(memberRow(gomez).get("status")).isEqualTo("ACTIVE");

        HttpResponse<String> sameDay = deactivate(staff, gomez, JOINED, "Error de alta");
        assertThat(sameDay.statusCode()).as(sameDay.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("Socio ya inactivo: responde MEMBER_ALREADY_INACTIVE con su fecha de baja y no cambia nada")
    void socioYaInactivo() {
        LocalDate leftOn = today.minusDays(40);
        long inactive = member("Lucía", "Pereyra", 1079, JOINED);
        jdbc.update("UPDATE members SET status = 'INACTIVE', left_on = ? WHERE id = ?", Date.valueOf(leftOn), inactive);

        HttpResponse<String> response = deactivate(staff, inactive, today, "Otra vez");

        Errors.verify(response, 409, "MEMBER_ALREADY_INACTIVE");
        assertThat((String) JsonPath.read(response.body(), "$.details.leftOn")).isEqualTo(leftOn.toString());
        assertThat(memberRow(inactive).get("left_on").toString()).isEqualTo(leftOn.toString());
        assertThat(statusChanges(inactive)).isEmpty();
    }

    // ------------------------------------------------------------------
    //  Lo que toca y lo que no
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sale del débito: deja de estar cubierto por su adhesión desde la fecha de la baja; los demás cubiertos siguen")
    void saleDelDebito() {
        long sister = member("Ana", "Gómez", 1080, JOINED);
        long payer = jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES ('Laura', 'Gómez') "
                + "RETURNING id", Long.class);
        long method = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, is_active) "
                + "VALUES ('DEBIT', 'Débito en cuenta', 'BANK', true) RETURNING id", Long.class);
        long mandate = jdbc.queryForObject("INSERT INTO debit_mandates (payer_person_id, payment_method_id, cbu, "
                + "authorized_on) VALUES (?, ?, '0110599520000001234567', DATE '2024-01-10') RETURNING id", Long.class,
                payer, method);
        long covered = mandateMember(mandate, gomez);
        long stays = mandateMember(mandate, sister);
        LocalDate leftOn = today.minusDays(2);

        HttpResponse<String> response = deactivate(staff, gomez, leftOn, "Se mudó de ciudad");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(removedOn(covered)).isEqualTo(leftOn);
        assertThat(removedOn(stays)).isNull();
    }

    @Test
    @DisplayName("Sigue en el grupo: un socio con grupo familiar sigue en él después de la baja")
    void sigueEnElGrupo() {
        long family = jdbc.queryForObject("INSERT INTO family_groups (name) VALUES ('Familia Gómez') RETURNING id",
                Long.class);
        jdbc.update("UPDATE members SET family_group_id = ? WHERE id = ?", family, gomez);

        HttpResponse<String> response = deactivate(staff, gomez, today, "Se mudó de ciudad");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) memberRow(gomez).get("family_group_id")).longValue()).isEqualTo(family);
    }

    @Test
    @DisplayName("La deuda anterior sobrevive: sus cargos pendientes siguen pendientes y con el mismo importe")
    void laDeudaAnteriorSobrevive() {
        long charge = pendingCharge(gomez, "18000");

        HttpResponse<String> response = deactivate(staff, gomez, today, "Se mudó de ciudad");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        Map<String, Object> row = jdbc.queryForMap("SELECT status::text AS status, amount FROM charges WHERE id = ?", charge);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("amount").toString()).isEqualTo("18000.00");
    }

    @Test
    @DisplayName("Atomicidad: si la baja se rechaza por una inscripción, no queda ni el estado, ni el historial, ni ninguna inscripción cerrada, ni el débito tocado")
    void atomicidad() {
        long open = enrollment(gomez, precompetitive, LocalDate.of(2024, 3, 5), null);
        enrollment(gomez, juvenile, today.minusDays(5), null);
        long payer = jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES ('Laura', 'Gómez') "
                + "RETURNING id", Long.class);
        long method = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, is_active) "
                + "VALUES ('DEBIT', 'Débito en cuenta', 'BANK', true) RETURNING id", Long.class);
        long mandate = jdbc.queryForObject("INSERT INTO debit_mandates (payer_person_id, payment_method_id, cbu, "
                + "authorized_on) VALUES (?, ?, '0110599520000001234567', DATE '2024-01-10') RETURNING id", Long.class,
                payer, method);
        long covered = mandateMember(mandate, gomez);

        HttpResponse<String> response = deactivate(staff, gomez, today.minusDays(10), "Se mudó de ciudad");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(409);
        Map<String, Object> row = memberRow(gomez);
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(row.get("left_on")).isNull();
        assertThat(statusChanges(gomez)).isEmpty();
        assertThat(endedOn(open)).isNull();
        assertThat(removedOn(covered)).isNull();
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Permisos: secretaría y administrador pueden dar de baja; contador, portero, profesor, socio y cobrador reciben FORBIDDEN")
    void permisos() {
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        HttpResponse<String> byAdmin = deactivate(loggedIn("admin@gmail.com"), gomez, today, "Se mudó de ciudad");
        assertThat(byAdmin.statusCode()).as(byAdmin.body()).isEqualTo(200);

        long other = member("Lucía", "Pereyra", 1079, JOINED);
        for (String role : List.of("ACCOUNTANT", "GATEKEEPER", "TEACHER", "MEMBER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Errors.verify(deactivate(loggedIn(email), other, today, "Se mudó"), 403, "FORBIDDEN");
        }
        assertThat(memberRow(other).get("status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("Socio inexistente: responde MEMBER_NOT_FOUND")
    void socioInexistente() {
        Errors.verify(deactivate(staff, 99999, today, "Se mudó"), 404, "MEMBER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no da de baja")
    void sinSesion() {
        Errors.verify(deactivate(new Client(port), gomez, today, "Se mudó"), 401, "UNAUTHENTICATED");
        assertThat(memberRow(gomez).get("status")).isEqualTo("ACTIVE");
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String url(long member) {
        return "/api/members/" + member + "/deactivate";
    }

    private static HttpResponse<String> deactivate(Client client, long member, LocalDate leftOn, String reason) {
        String reasonJson = reason == null ? "null" : "\"" + reason + "\"";
        return client.post(url(member), "{\"leftOn\": \"" + leftOn + "\", \"reason\": " + reasonJson + "}");
    }

    private static List<String> fields(HttpResponse<String> response) {
        return JsonPath.read(response.body(), "$.details.fields");
    }

    private long group(long discipline, String name) {
        return jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, capacity, is_active) "
                + "VALUES (?, ?, 20, true) RETURNING id", Long.class, discipline, name);
    }

    private long member(String firstName, String lastName, int number, LocalDate joinedOn) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) "
                + "VALUES (?, ?, DATE '1990-01-01') RETURNING id", Long.class, firstName, lastName);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                + "VALUES (?, ?, ?, 'ACTIVE', ?) RETURNING id", Long.class, person, number, category,
                Date.valueOf(joinedOn));
    }

    private long enrollment(long member, long group, LocalDate enrolledOn, LocalDate endedOn) {
        return jdbc.queryForObject("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on) "
                + "VALUES (?, ?, ?, ?) RETURNING id", Long.class, member, group, Date.valueOf(enrolledOn),
                endedOn == null ? null : Date.valueOf(endedOn));
    }

    private long mandateMember(long mandate, long member) {
        return jdbc.queryForObject("INSERT INTO debit_mandate_members (debit_mandate_id, member_id, added_on) "
                + "VALUES (?, ?, DATE '2024-01-10') RETURNING id", Long.class, mandate, member);
    }

    /** Un cargo pendiente del período actual, de otro concepto, a nombre del socio. */
    private long pendingCharge(long member, String amount) {
        long account = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, "
                + "is_active) VALUES ('4.1.9.01.001', 'Varios', 'INCOME', true, true) RETURNING id", Long.class);
        long concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VARIOS', 'Varios', ?) RETURNING id", Long.class, account);
        long period = jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) "
                + "RETURNING id", Long.class, today.getYear(), today.getMonthValue(),
                Date.valueOf(today.withDayOfMonth(10)));
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "concept_id, description, amount, income_account_id, status) VALUES (?, ?, ?, 'OTHER', ?, "
                + "'Varios del mes', ?, ?, 'PENDING') RETURNING id", Long.class, period, member, person, concept,
                new java.math.BigDecimal(amount), account);
    }

    private Map<String, Object> memberRow(long member) {
        return jdbc.queryForMap("SELECT status::text AS status, left_on, member_number, family_group_id FROM members "
                + "WHERE id = ?", member);
    }

    private List<Map<String, Object>> statusChanges(long member) {
        return jdbc.queryForList("SELECT status::text AS status, reason, changed_by_user_id, created_at "
                + "FROM member_status_changes WHERE member_id = ? ORDER BY id", member);
    }

    private LocalDate endedOn(long enrollment) {
        Date date = jdbc.queryForObject("SELECT ended_on FROM enrollments WHERE id = ?", Date.class, enrollment);
        return date == null ? null : date.toLocalDate();
    }

    private LocalDate removedOn(long mandateMember) {
        Date date = jdbc.queryForObject("SELECT removed_on FROM debit_mandate_members WHERE id = ?", Date.class,
                mandateMember);
        return date == null ? null : date.toLocalDate();
    }
}
