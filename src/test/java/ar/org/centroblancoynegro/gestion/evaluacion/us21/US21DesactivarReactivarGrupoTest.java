package ar.org.centroblancoynegro.gestion.evaluacion.us21;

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
 * Tests ocultos de la US-21 · Desactivar y reactivar un grupo de disciplina.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador. Después de cada
 * operación miran la base para confirmar qué quedó guardado.
 *
 * Datos base: Natación · Pre-competitivo, activo, sin inscripciones.
 *
 * Que desde el rechazo se pueda ir al cierre en bloque es de la pantalla y va
 * en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-21 · Desactivar y reactivar un grupo de disciplina")
class US21DesactivarReactivarGrupoTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final LocalDate MARCH_14 = LocalDate.of(2026, 3, 14);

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
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, inscripciones, horarios, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, teachers, "
                + "billable_concepts, billing_periods RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        category = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES ('Activo mayor', true) RETURNING id", Long.class);
        natacion = createDiscipline("Natación");
        group = createGroup(natacion, "Pre-competitivo", true);
        nextMemberNumber = 2100;
    }

    // ------------------------------------------------------------------
    //  Desactivar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Desactivación válida: un grupo sin inscripciones queda inactivo y la respuesta es el grupo")
    void desactivacionValida() {
        HttpResponse<String> response = staff.post(deactivate(group), "");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.id")).longValue()).isEqualTo(group);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isFalse();
        assertThat(isActive(group)).isFalse();
        assertThat((Boolean) JsonPath.read(staff.get("/api/discipline-groups/" + group).body(), "$.isActive")).isFalse();
    }

    @Test
    @DisplayName("Bloqueo con inscripciones activas: responde GROUP_HAS_ACTIVE_ENROLLMENTS con la cantidad, y el grupo sigue activo")
    void bloqueoConInscripcionesActivas() {
        enroll(createMember("Juana", "Peralta"), MARCH_14, null);
        enroll(createMember("Tomás", "Domínguez"), MARCH_14, null);
        enroll(createMember("Ana", "Ríos"), MARCH_14, LocalDate.of(2026, 6, 30));

        HttpResponse<String> response = staff.post(deactivate(group), "");

        Errors.verify(response, 409, "GROUP_HAS_ACTIVE_ENROLLMENTS");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.activeEnrollments")).intValue()).isEqualTo(2);
        assertThat(isActive(group)).isTrue();
    }

    @Test
    @DisplayName("El bloqueo mira solo las inscripciones activas: con todas cerradas, también las cerradas hoy, se desactiva")
    void elBloqueoMiraSoloLasActivas() {
        enroll(createMember("Juana", "Peralta"), MARCH_14, LocalDate.of(2026, 6, 30));
        enroll(createMember("Tomás", "Domínguez"), MARCH_14, today);

        HttpResponse<String> response = staff.post(deactivate(group), "");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(isActive(group)).isFalse();
    }

    @Test
    @DisplayName("Bajas programadas bloquean: con inscripciones de baja programada para mañana responde GROUP_HAS_ACTIVE_ENROLLMENTS")
    void bajasProgramadasBloquean() {
        enroll(createMember("Juana", "Peralta"), MARCH_14, today.plusDays(1));
        enroll(createMember("Tomás", "Domínguez"), MARCH_14, today.plusDays(20));

        HttpResponse<String> response = staff.post(deactivate(group), "");

        Errors.verify(response, 409, "GROUP_HAS_ACTIVE_ENROLLMENTS");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.activeEnrollments")).intValue()).isEqualTo(2);
        assertThat(isActive(group)).isTrue();
    }

    @Test
    @DisplayName("Sin cascada sobre las inscripciones: las cerradas conservan sus fechas y no se modifican")
    void sinCascadaSobreLasInscripciones() {
        long first = enroll(createMember("Juana", "Peralta"), MARCH_14, LocalDate.of(2026, 6, 30));
        long second = enroll(createMember("Tomás", "Domínguez"), LocalDate.of(2025, 3, 1), LocalDate.of(2025, 11, 30));
        List<Map<String, Object>> before = enrollments();

        staff.post(deactivate(group), "");

        assertThat(enrollments()).isEqualTo(before);
        assertThat(endedOn(first)).isEqualTo("2026-06-30");
        assertThat(endedOn(second)).isEqualTo("2025-11-30");
    }

    @Test
    @DisplayName("Sin cascada sobre lo demás: horarios, profesores, conceptos, precios y meses de cobro siguen igual")
    void sinCascadaSobreLoDemas() {
        jdbc.update("INSERT INTO group_schedules (discipline_group_id, weekday, start_time, end_time, location) "
                + "VALUES (?, 2, '18:00', '19:30', 'Natatorio')", group);
        long teacherPerson = jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES ('Laura', 'Méndez') "
                + "RETURNING id", Long.class);
        long teacher = jdbc.queryForObject("INSERT INTO teachers (person_id) VALUES (?) RETURNING id", Long.class,
                teacherPerson);
        jdbc.update("INSERT INTO group_teachers (discipline_group_id, teacher_id) VALUES (?, ?)", group, teacher);
        long concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default) "
                + "VALUES ('ACTIVITY', ?, true) RETURNING id", Long.class, group);
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, 12000, DATE '2026-01-01')",
                concept);
        jdbc.update("INSERT INTO group_billing_months (discipline_group_id, month) VALUES (?, 3), (?, 4)", group, group);
        String snapshot = snapshot();

        HttpResponse<String> response = staff.post(deactivate(group), "");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(snapshot()).isEqualTo(snapshot);
    }

    @Test
    @DisplayName("La fila se conserva: el grupo no se borra y conserva todos sus datos, salvo el estado")
    void laFilaSeConserva() {
        Map<String, Object> before = groupRow();

        staff.post(deactivate(group), "");

        Map<String, Object> after = groupRow();
        assertThat(after.get("is_active")).isEqualTo(false);
        before.remove("is_active");
        before.remove("updated_at");
        after.remove("is_active");
        after.remove("updated_at");
        assertThat(after).isEqualTo(before);
    }

    // ------------------------------------------------------------------
    //  Reactivar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Reactivación: un grupo inactivo vuelve a estar activo y sus inscripciones cerradas siguen cerradas")
    void reactivacion() {
        long closed = enroll(createMember("Juana", "Peralta"), MARCH_14, LocalDate.of(2026, 6, 30));
        jdbc.update("UPDATE discipline_groups SET is_active = false WHERE id = ?", group);

        HttpResponse<String> response = staff.post(reactivate(group), "");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();
        assertThat(isActive(group)).isTrue();
        assertThat(endedOn(closed)).isEqualTo("2026-06-30");
    }

    @Test
    @DisplayName("No se puede reactivar bajo una disciplina apagada: responde DISCIPLINE_INACTIVE y el grupo sigue inactivo")
    void noSePuedeReactivarBajoUnaDisciplinaApagada() {
        jdbc.update("UPDATE discipline_groups SET is_active = false WHERE id = ?", group);
        jdbc.update("UPDATE disciplines SET is_active = false WHERE id = ?", natacion);

        Errors.verify(staff.post(reactivate(group), ""), 409, "DISCIPLINE_INACTIVE");
        assertThat(isActive(group)).isFalse();
    }

    @Test
    @DisplayName("Secretaría y administrador: el administrador desactiva y reactiva; contador, portero y cobrador reciben FORBIDDEN")
    void permisos() {
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client admin = loggedIn("admin@gmail.com");
        long inactive = createGroup(natacion, "Escuelita", false);

        for (String role : List.of("ACCOUNTANT", "GATEKEEPER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Client client = loggedIn(email);
            Errors.verify(client.post(deactivate(group), ""), 403, "FORBIDDEN");
            Errors.verify(client.post(reactivate(inactive), ""), 403, "FORBIDDEN");
        }
        assertThat(isActive(group)).isTrue();
        assertThat(isActive(inactive)).isFalse();

        assertThat(admin.post(deactivate(group), "").statusCode()).isEqualTo(200);
        assertThat(admin.post(reactivate(inactive), "").statusCode()).isEqualTo(200);
        assertThat(isActive(group)).isFalse();
        assertThat(isActive(inactive)).isTrue();
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Desactivar un grupo ya inactivo responde GROUP_ALREADY_INACTIVE")
    void desactivarUnGrupoYaInactivo() {
        jdbc.update("UPDATE discipline_groups SET is_active = false WHERE id = ?", group);

        Errors.verify(staff.post(deactivate(group), ""), 409, "GROUP_ALREADY_INACTIVE");
    }

    @Test
    @DisplayName("Reactivar un grupo ya activo responde GROUP_ALREADY_ACTIVE")
    void reactivarUnGrupoYaActivo() {
        Errors.verify(staff.post(reactivate(group), ""), 409, "GROUP_ALREADY_ACTIVE");
        assertThat(isActive(group)).isTrue();
    }

    @Test
    @DisplayName("Grupo inexistente: las dos acciones responden GROUP_NOT_FOUND")
    void grupoInexistente() {
        Errors.verify(staff.post(deactivate(99999), ""), 404, "GROUP_NOT_FOUND");
        Errors.verify(staff.post(reactivate(99999), ""), 404, "GROUP_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y el grupo no cambia")
    void sinSesion() {
        Errors.verify(new Client(port).post(deactivate(group), ""), 401, "UNAUTHENTICATED");
        assertThat(isActive(group)).isTrue();
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String deactivate(long groupId) {
        return "/api/discipline-groups/" + groupId + "/deactivate";
    }

    private static String reactivate(long groupId) {
        return "/api/discipline-groups/" + groupId + "/reactivate";
    }

    private boolean isActive(long groupId) {
        return jdbc.queryForObject("SELECT is_active FROM discipline_groups WHERE id = ?", Boolean.class, groupId);
    }

    private Map<String, Object> groupRow() {
        return jdbc.queryForMap("SELECT * FROM discipline_groups WHERE id = ?", group);
    }

    private List<Map<String, Object>> enrollments() {
        return jdbc.queryForList("SELECT * FROM enrollments ORDER BY id");
    }

    /** Horarios, profesores, conceptos, precios y meses de cobro del grupo, como texto para comparar. */
    private String snapshot() {
        return String.join("\n",
                jdbc.queryForList("SELECT * FROM group_schedules WHERE discipline_group_id = ? ORDER BY id", group)
                        .toString(),
                jdbc.queryForList("SELECT id, discipline_group_id, teacher_id, role::text FROM group_teachers "
                        + "WHERE discipline_group_id = ? ORDER BY id", group).toString(),
                jdbc.queryForList("SELECT * FROM billable_concepts WHERE discipline_group_id = ? ORDER BY id", group)
                        .toString(),
                jdbc.queryForList("SELECT cp.* FROM concept_prices cp JOIN billable_concepts bc ON bc.id = cp.concept_id "
                        + "WHERE bc.discipline_group_id = ? ORDER BY cp.id", group).toString(),
                jdbc.queryForList("SELECT * FROM group_billing_months WHERE discipline_group_id = ? ORDER BY id", group)
                        .toString());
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

    private long createGroup(long disciplineId, String name, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, capacity, is_active) VALUES (?, ?, 20, ?) "
                        + "RETURNING id", Long.class, disciplineId, name, active);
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

    private long enroll(long memberId, LocalDate enrolledOn, LocalDate endedOn) {
        return jdbc.queryForObject(
                "INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on) VALUES (?, ?, ?, ?) "
                        + "RETURNING id",
                Long.class, memberId, group, Date.valueOf(enrolledOn), endedOn == null ? null : Date.valueOf(endedOn));
    }
}
