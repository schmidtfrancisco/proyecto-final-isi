package ar.org.centroblancoynegro.gestion.evaluacion.us30;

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
 * Tests ocultos de la US-30 · Dar de baja una inscripción de un socio.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador. Después de cada baja
 * miran la base para confirmar qué quedó guardado.
 * La fecha por defecto, qué muestra el modal y que la acción no se ofrezca
 * son de la pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-30 · Dar de baja una inscripción de un socio")
class US30DarDeBajaInscripcionTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    long category;

    long natacion;

    /** Natación · Pre-competitivo. */
    long group;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, inscripciones, cargos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, "
                + "billable_concepts, billing_periods RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        category = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES ('Activo mayor', true) RETURNING id", Long.class);
        natacion = createDiscipline("Natación");
        group = createGroup(natacion, "Pre-competitivo");
        nextMemberNumber = 3000;
    }

    // ------------------------------------------------------------------
    //  La baja
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Baja válida: con la fecha de hoy queda cerrada, deja de estar activa y sale del listado de inscriptos")
    void bajaValida() {
        long member = createMember("Juana", "Peralta");
        long enrollment = enroll(member, group, LocalDate.of(2026, 3, 14), null);

        HttpResponse<String> response = staff.post(endUrl(enrollment), request(today));

        assertThat(response.statusCode()).isEqualTo(200);
        String body = response.body();
        assertThat(((Number) JsonPath.read(body, "$.id")).longValue()).isEqualTo(enrollment);
        assertThat((String) JsonPath.read(body, "$.endedOn")).isEqualTo(today.toString());
        assertThat((String) JsonPath.read(body, "$.enrolledOn")).isEqualTo("2026-03-14");
        assertThat((Boolean) JsonPath.read(body, "$.isActive")).isFalse();
        assertThat(((Number) JsonPath.read(body, "$.member.id")).longValue()).isEqualTo(member);
        assertThat(((Number) JsonPath.read(body, "$.group.id")).longValue()).isEqualTo(group);
        assertThat(endedOn(enrollment)).isEqualTo(today.toString());
        assertThat(activeIds(group)).doesNotContain(enrollment);
    }

    @Test
    @DisplayName("Baja válida: también con una fecha pasada, posterior a la inscripción")
    void bajaConFechaPasada() {
        long enrollment = enroll(createMember("Juana", "Peralta"), group, LocalDate.of(2026, 3, 14), null);

        HttpResponse<String> response = staff.post(endUrl(enrollment), request(LocalDate.of(2026, 6, 30)));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isFalse();
        assertThat(endedOn(enrollment)).isEqualTo("2026-06-30");
    }

    @Test
    @DisplayName("Fecha anterior a la inscripción: un día antes responde END_BEFORE_ENROLLMENT y la inscripción no cambia")
    void fechaAnteriorALaInscripcion() {
        long enrollment = enroll(createMember("Juana", "Peralta"), group, LocalDate.of(2026, 3, 14), null);

        HttpResponse<String> response = staff.post(endUrl(enrollment), request(LocalDate.of(2026, 3, 13)));

        Errors.verify(response, 400, "END_BEFORE_ENROLLMENT");
        assertThat((String) JsonPath.read(response.body(), "$.details.enrolledOn")).isEqualTo("2026-03-14");
        assertThat(endedOn(enrollment)).isNull();
    }

    @Test
    @DisplayName("Baja programada: con fecha de mañana queda con esa fecha y sigue activa en el listado de inscriptos")
    void bajaProgramada() {
        long enrollment = enroll(createMember("Juana", "Peralta"), group, LocalDate.of(2026, 3, 14), null);
        LocalDate tomorrow = today.plusDays(1);

        HttpResponse<String> response = staff.post(endUrl(enrollment), request(tomorrow));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.endedOn")).isEqualTo(tomorrow.toString());
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();
        assertThat(endedOn(enrollment)).isEqualTo(tomorrow.toString());
        assertThat(activeIds(group)).contains(enrollment);
    }

    @Test
    @DisplayName("Baja el mismo día: inscripto hoy, se lo da de baja hoy y se acepta")
    void bajaElMismoDia() {
        long enrollment = enroll(createMember("Juana", "Peralta"), group, today, null);

        HttpResponse<String> response = staff.post(endUrl(enrollment), request(today));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(endedOn(enrollment)).isEqualTo(today.toString());
    }

    @Test
    @DisplayName("Inscripción ya cerrada: si la fecha de cierre ya llegó (ayer u hoy) responde ENROLLMENT_ALREADY_ENDED")
    void inscripcionYaCerrada() {
        long closedYesterday = enroll(createMember("Juana", "Peralta"), group, LocalDate.of(2025, 3, 1),
                today.minusDays(1));
        long closesToday = enroll(createMember("Luis", "Medina"), group, LocalDate.of(2025, 3, 1), today);

        HttpResponse<String> yesterday = staff.post(endUrl(closedYesterday), request(today));
        HttpResponse<String> sameDay = staff.post(endUrl(closesToday), request(today.plusDays(5)));

        Errors.verify(yesterday, 409, "ENROLLMENT_ALREADY_ENDED");
        assertThat((String) JsonPath.read(yesterday.body(), "$.details.endedOn"))
                .isEqualTo(today.minusDays(1).toString());
        Errors.verify(sameDay, 409, "ENROLLMENT_ALREADY_ENDED");
        assertThat(endedOn(closedYesterday)).isEqualTo(today.minusDays(1).toString());
        assertThat(endedOn(closesToday)).isEqualTo(today.toString());
    }

    @Test
    @DisplayName("Inscripción ya cerrada: con una baja programada, la nueva fecha la reemplaza, para atrasarla o adelantarla a hoy")
    void cambiarUnaBajaProgramada() {
        long postponed = enroll(createMember("Juana", "Peralta"), group, LocalDate.of(2026, 3, 14), today.plusDays(5));
        long advanced = enroll(createMember("Luis", "Medina"), group, LocalDate.of(2026, 3, 14), today.plusDays(20));

        HttpResponse<String> later = staff.post(endUrl(postponed), request(today.plusDays(30)));
        HttpResponse<String> now = staff.post(endUrl(advanced), request(today));

        assertThat(later.statusCode()).isEqualTo(200);
        assertThat(endedOn(postponed)).isEqualTo(today.plusDays(30).toString());
        assertThat((Boolean) JsonPath.read(later.body(), "$.isActive")).isTrue();
        assertThat(now.statusCode()).isEqualTo(200);
        assertThat(endedOn(advanced)).isEqualTo(today.toString());
        assertThat((Boolean) JsonPath.read(now.body(), "$.isActive")).isFalse();
    }

    // ------------------------------------------------------------------
    //  Lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("La fila se conserva: no se borra y conserva su socio, grupo, fecha de inicio y tarifa")
    void laFilaSeConserva() {
        long member = createMember("Juana", "Peralta");
        long fixed = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, name, "
                + "is_default) VALUES ('ACTIVITY', ?, 'Medio mes', false) RETURNING id", Long.class, group);
        long enrollment = enroll(member, group, LocalDate.of(2026, 3, 14), null);
        jdbc.update("UPDATE enrollments SET concept_id = ? WHERE id = ?", fixed, enrollment);

        assertThat(staff.post(endUrl(enrollment), request(today)).statusCode()).isEqualTo(200);

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM enrollments WHERE id = ?", enrollment);
        assertThat(((Number) row.get("member_id")).longValue()).isEqualTo(member);
        assertThat(((Number) row.get("discipline_group_id")).longValue()).isEqualTo(group);
        assertThat(row.get("enrolled_on").toString()).isEqualTo("2026-03-14");
        assertThat(((Number) row.get("concept_id")).longValue()).isEqualTo(fixed);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM enrollments", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("Los cargos no se tocan: los cargos pendientes de esa actividad siguen pendientes")
    void losCargosNoSeTocan() {
        long member = createMember("Juana", "Peralta");
        long enrollment = enroll(member, group, LocalDate.of(2026, 3, 14), null);
        long charge = activityCharge(member, enrollment);

        assertThat(staff.post(endUrl(enrollment), request(today)).statusCode()).isEqualTo(200);

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status::text AS status, amount, enrollment_id FROM charges WHERE id = ?", charge);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(((Number) row.get("enrollment_id")).longValue()).isEqualTo(enrollment);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM charges", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("No afecta otras actividades: la inscripción del socio en otro grupo sigue activa")
    void noAfectaOtrasActividades() {
        long member = createMember("Juana", "Peralta");
        long voley = createGroup(createDiscipline("Vóley"), "Sub-14");
        long enrollment = enroll(member, group, LocalDate.of(2026, 3, 14), null);
        long other = enroll(member, voley, LocalDate.of(2026, 3, 1), null);

        assertThat(staff.post(endUrl(enrollment), request(today)).statusCode()).isEqualTo(200);

        assertThat(endedOn(other)).isNull();
        assertThat(activeIds(voley)).containsExactly(other);
    }

    @Test
    @DisplayName("El socio no se toca: dado de baja de su única actividad, sigue activo como socio")
    void elSocioNoSeToca() {
        long member = createMember("Juana", "Peralta");
        long enrollment = enroll(member, group, LocalDate.of(2026, 3, 14), null);

        assertThat(staff.post(endUrl(enrollment), request(today)).statusCode()).isEqualTo(200);

        Map<String, Object> row = jdbc.queryForMap("SELECT status::text AS status, left_on FROM members WHERE id = ?",
                member);
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(row.get("left_on")).isNull();
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Permisos: el contador no puede dar de baja, el administrador sí")
    void permisos() {
        long enrollment = enroll(createMember("Juana", "Peralta"), group, LocalDate.of(2026, 3, 14), null);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").post(endUrl(enrollment), request(today)), 403, "FORBIDDEN");
        assertThat(endedOn(enrollment)).isNull();
        assertThat(loggedIn("admin@gmail.com").post(endUrl(enrollment), request(today)).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("Datos inválidos: sin fecha o con una fecha mal escrita responde VALIDATION_ERROR")
    void datosInvalidos() {
        long enrollment = enroll(createMember("Juana", "Peralta"), group, LocalDate.of(2026, 3, 14), null);

        HttpResponse<String> missing = staff.post(endUrl(enrollment), "{}");
        HttpResponse<String> badDate = staff.post(endUrl(enrollment), "{\"endedOn\": \"31/02/2026\"}");

        Errors.verify(missing, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(missing.body(), "$.details.fields")).contains("endedOn");
        Errors.verify(badDate, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(badDate.body(), "$.details.fields")).contains("endedOn");
        assertThat(endedOn(enrollment)).isNull();
    }

    @Test
    @DisplayName("Inscripción inexistente: responde 404 ENROLLMENT_NOT_FOUND")
    void inscripcionInexistente() {
        Errors.verify(staff.post(endUrl(9999), request(today)), 404, "ENROLLMENT_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y la inscripción no cambia")
    void sinSesion() {
        long enrollment = enroll(createMember("Juana", "Peralta"), group, LocalDate.of(2026, 3, 14), null);

        Errors.verify(new Client(port).post(endUrl(enrollment), request(today)), 401, "UNAUTHENTICATED");
        assertThat(endedOn(enrollment)).isNull();
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String endUrl(long enrollmentId) {
        return "/api/enrollments/" + enrollmentId + "/end";
    }

    private static String request(LocalDate endedOn) {
        return "{\"endedOn\": \"" + endedOn + "\"}";
    }

    /** Los ids del listado de inscriptos activos del grupo (US-32). */
    private List<Long> activeIds(long groupId) {
        HttpResponse<String> response = staff.get("/api/discipline-groups/" + groupId + "/enrollments");
        assertThat(response.statusCode()).isEqualTo(200);
        List<Number> ids = JsonPath.read(response.body(), "$[*].id");
        return ids.stream().map(Number::longValue).toList();
    }

    private String endedOn(long enrollmentId) {
        Date date = jdbc.queryForObject("SELECT ended_on FROM enrollments WHERE id = ?", Date.class, enrollmentId);
        return date == null ? null : date.toString();
    }

    private long createDiscipline(String name) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) VALUES (?, 'tabler:ball', '#1D4ED8', true) "
                        + "RETURNING id", Long.class, name);
    }

    private long createGroup(long disciplineId, String name) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, capacity, is_active) VALUES (?, ?, 20, true) "
                        + "RETURNING id", Long.class, disciplineId, name);
    }

    private long createMember(String firstName, String lastName) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, DATE '1990-01-01') RETURNING id",
                Long.class, firstName, lastName);
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id",
                Long.class, person, nextMemberNumber++, category);
    }

    private long enroll(long memberId, long groupId, LocalDate enrolledOn, LocalDate endedOn) {
        return jdbc.queryForObject(
                "INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on) VALUES (?, ?, ?, ?) "
                        + "RETURNING id",
                Long.class, memberId, groupId, Date.valueOf(enrolledOn), endedOn == null ? null : Date.valueOf(endedOn));
    }

    /** Un cargo de actividad pendiente de esa inscripción, de abril de 2026. */
    private long activityCharge(long memberId, long enrollmentId) {
        long account = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES ('4.1.2.06.001', 'Natación', 'INCOME', true, true) RETURNING id", Long.class);
        long concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default) "
                + "VALUES ('ACTIVITY', ?, true) RETURNING id", Long.class, group);
        long period = jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) "
                + "VALUES (2026, 4, DATE '2026-04-10') RETURNING id", Long.class);
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "enrollment_id, concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'ACTIVITY', ?, ?, 'Natación · Pre-competitivo - Abril 2026', 12000, ?, 'PENDING') "
                + "RETURNING id", Long.class, period, memberId, person, enrollmentId, concept, account);
    }
}
