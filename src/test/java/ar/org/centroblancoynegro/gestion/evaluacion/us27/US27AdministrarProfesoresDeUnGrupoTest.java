package ar.org.centroblancoynegro.gestion.evaluacion.us27;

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
 * Tests ocultos de la US-27 · Administrar profesores de un grupo de disciplina.
 *
 * Son de caja negra: profesores, grupos, asignaciones e inscripciones se cargan
 * con SQL directo; las asignaciones se crean, cambian y quitan por HTTP y
 * después se mira la base para confirmar qué quedó guardado.
 *
 * Datos base: la disciplina Vóley con los grupos Sub-14 y Sub-16, activos; los
 * profesores activos Hernán Costa, Vanina Ruiz y Julián Moreno, con teléfono y
 * mail.
 *
 * Las acciones de cada fila, que el titular no ofrezca pasar a titular, que
 * los selectores muestren solo profesores y grupos activos, la confirmación al
 * desvincular con sus avisos y que la acción no se ofrezca a otros roles van
 * en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-27 · Administrar profesores de un grupo de disciplina")
class US27AdministrarProfesoresDeUnGrupoTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/group-teachers";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    long volley;

    long sub14;

    long sub16;

    long costa;

    long ruiz;

    long moreno;

    int nextDocument;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, profesores, asignaciones, inscripciones).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, "
                + "billable_concepts, billing_periods RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        nextDocument = 30000001;

        volley = jdbc.queryForObject("INSERT INTO disciplines (name, icon, color_hex, is_active) "
                + "VALUES ('Vóley', 'tabler:ball-volleyball', '#1D4ED8', true) RETURNING id", Long.class);
        sub14 = group("Sub-14", true);
        sub16 = group("Sub-16", true);
        costa = teacher("Hernán", "Costa", true);
        ruiz = teacher("Vanina", "Ruiz", true);
        moreno = teacher("Julián", "Moreno", true);
    }

    // ------------------------------------------------------------------
    //  Asignación
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Asignar un titular: en un grupo sin profesores queda asignado como titular; 201 con Location y la asignación")
    void asignarUnTitular() {
        HttpResponse<String> response = assign(staff, sub14, costa, "HEAD");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith(URL + "/" + id));
        assertThat((String) JsonPath.read(response.body(), "$.role")).isEqualTo("HEAD");
        assertThat(((Number) JsonPath.read(response.body(), "$.group.id")).longValue()).isEqualTo(sub14);
        assertThat((String) JsonPath.read(response.body(), "$.group.name")).isEqualTo("Sub-14");
        assertThat(((Number) JsonPath.read(response.body(), "$.teacher.id")).longValue()).isEqualTo(costa);
        assertThat((String) JsonPath.read(response.body(), "$.teacher.lastName")).isEqualTo("Costa");
        assertThat(roles(sub14)).containsExactly(Map.entry(costa, "HEAD"));
    }

    @Test
    @DisplayName("Asignar ayudantes: con titular, el nuevo queda como ayudante y el titular no cambia")
    void asignarAyudantes() {
        link(sub14, costa, "HEAD");

        HttpResponse<String> response = assign(staff, sub14, ruiz, "ASSISTANT");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat((String) JsonPath.read(response.body(), "$.role")).isEqualTo("ASSISTANT");
        assertThat(roles(sub14)).containsOnly(Map.entry(costa, "HEAD"), Map.entry(ruiz, "ASSISTANT"));
    }

    @Test
    @DisplayName("Varios ayudantes: con titular y un ayudante, un segundo ayudante se acepta")
    void variosAyudantes() {
        link(sub14, costa, "HEAD");
        link(sub14, ruiz, "ASSISTANT");

        HttpResponse<String> response = assign(staff, sub14, moreno, "ASSISTANT");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(roles(sub14)).containsOnly(Map.entry(costa, "HEAD"), Map.entry(ruiz, "ASSISTANT"),
                Map.entry(moreno, "ASSISTANT"));
    }

    @Test
    @DisplayName("Asignar titular cuando ya hay uno: el nuevo queda como titular y el anterior pasa a ayudante")
    void asignarTitularCuandoYaHayUno() {
        link(sub14, costa, "HEAD");
        link(sub14, ruiz, "ASSISTANT");

        HttpResponse<String> response = assign(staff, sub14, moreno, "HEAD");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat((String) JsonPath.read(response.body(), "$.role")).isEqualTo("HEAD");
        assertThat(roles(sub14)).containsOnly(Map.entry(moreno, "HEAD"), Map.entry(costa, "ASSISTANT"),
                Map.entry(ruiz, "ASSISTANT"));
    }

    @Test
    @DisplayName("Cambiar el titular: un ayudante pasa a titular y el titular anterior pasa a ayudante")
    void cambiarElTitular() {
        link(sub14, costa, "HEAD");
        long assistant = link(sub14, ruiz, "ASSISTANT");

        HttpResponse<String> response = staff.post(URL + "/" + assistant + "/make-head", "{}");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.id")).longValue()).isEqualTo(assistant);
        assertThat((String) JsonPath.read(response.body(), "$.role")).isEqualTo("HEAD");
        assertThat(roles(sub14)).containsOnly(Map.entry(ruiz, "HEAD"), Map.entry(costa, "ASSISTANT"));
    }

    @Test
    @DisplayName("Cambiar el titular: en un grupo sin titular, el ayudante pasa a titular")
    void cambiarElTitularSinTitularPrevio() {
        long assistant = link(sub14, ruiz, "ASSISTANT");

        HttpResponse<String> response = staff.post(URL + "/" + assistant + "/make-head", "{}");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(roles(sub14)).containsOnly(Map.entry(ruiz, "HEAD"));
    }

    @Test
    @DisplayName("Profesor repetido: asignar otra vez al mismo profesor responde TEACHER_ALREADY_ASSIGNED y no cambia nada")
    void profesorRepetido() {
        link(sub14, costa, "HEAD");
        link(sub14, ruiz, "ASSISTANT");

        HttpResponse<String> again = assign(staff, sub14, ruiz, "ASSISTANT");
        HttpResponse<String> asHead = assign(staff, sub14, ruiz, "HEAD");

        Errors.verify(again, 409, "TEACHER_ALREADY_ASSIGNED");
        Errors.verify(asHead, 409, "TEACHER_ALREADY_ASSIGNED");
        assertThat(roles(sub14)).containsOnly(Map.entry(costa, "HEAD"), Map.entry(ruiz, "ASSISTANT"));
    }

    // ------------------------------------------------------------------
    //  Desde la ficha de grupo
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado de profesores: la ficha del grupo trae cada profesor con su rol, nombre, teléfono, mail y estado")
    void listadoDeProfesores() {
        long head = link(sub14, costa, "HEAD");
        long assistant = link(sub14, ruiz, "ASSISTANT");
        link(sub16, moreno, "HEAD");

        HttpResponse<String> response = staff.get("/api/discipline-groups/" + sub14 + "/teachers");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        List<Map<String, Object>> rows = JsonPath.read(response.body(), "$");
        assertThat(rows).hasSize(2);
        Map<String, Object> headRow = rowWithId(rows, head);
        assertThat(headRow).containsEntry("role", "HEAD");
        Map<String, Object> headTeacher = teacherOf(headRow);
        assertThat(((Number) headTeacher.get("id")).longValue()).isEqualTo(costa);
        assertThat(headTeacher).containsEntry("firstName", "Hernán").containsEntry("lastName", "Costa")
                .containsEntry("phone", phoneOf(costa)).containsEntry("email", emailOf(costa))
                .containsEntry("isActive", true);
        assertThat(rowWithId(rows, assistant)).containsEntry("role", "ASSISTANT");
    }

    @Test
    @DisplayName("El profesor se valida igual al confirmar: uno desactivado responde TEACHER_INACTIVE y no se asigna")
    void elProfesorSeValidaAlConfirmar() {
        jdbc.update("UPDATE teachers SET is_active = false WHERE id = ?", moreno);

        HttpResponse<String> response = assign(staff, sub14, moreno, "ASSISTANT");

        Errors.verify(response, 409, "TEACHER_INACTIVE");
        assertThat(roles(sub14)).isEmpty();
    }

    @Test
    @DisplayName("Grupo desactivado: no se le pueden asignar profesores (GROUP_INACTIVE), pero sí desvincularlos")
    void grupoDesactivado() {
        long veterans = group("Veteranos", false);
        long assignment = link(veterans, costa, "HEAD");

        Errors.verify(assign(staff, veterans, ruiz, "ASSISTANT"), 409, "GROUP_INACTIVE");
        assertThat(roles(veterans)).containsOnly(Map.entry(costa, "HEAD"));

        HttpResponse<String> removed = staff.delete(URL + "/" + assignment);
        assertThat(removed.statusCode()).as(removed.body()).isEqualTo(204);
        assertThat(roles(veterans)).isEmpty();
    }

    // ------------------------------------------------------------------
    //  Desde la ficha del profesor
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado de grupos: la ficha del profesor trae cada grupo con su rol, nombre, disciplina, estado e inscripciones activas")
    void listadoDeGrupos() {
        long head = link(sub14, costa, "HEAD");
        long assistant = link(sub16, costa, "ASSISTANT");
        link(sub14, ruiz, "ASSISTANT");
        enroll(sub14, null);
        enroll(sub14, today.plusDays(20));
        enroll(sub14, today.minusDays(3));

        HttpResponse<String> response = staff.get("/api/teachers/" + costa + "/groups");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        List<Map<String, Object>> rows = JsonPath.read(response.body(), "$");
        assertThat(rows).hasSize(2);
        Map<String, Object> first = rowWithId(rows, head);
        assertThat(first).containsEntry("role", "HEAD");
        @SuppressWarnings("unchecked")
        Map<String, Object> group = (Map<String, Object>) first.get("group");
        assertThat(((Number) group.get("id")).longValue()).isEqualTo(sub14);
        assertThat(group).containsEntry("name", "Sub-14").containsEntry("isActive", true);
        assertThat(((Number) group.get("activeEnrollments")).intValue()).isEqualTo(2);
        @SuppressWarnings("unchecked")
        Map<String, Object> discipline = (Map<String, Object>) group.get("discipline");
        assertThat(discipline).containsEntry("name", "Vóley");
        Map<String, Object> second = rowWithId(rows, assistant);
        assertThat(second).containsEntry("role", "ASSISTANT");
        @SuppressWarnings("unchecked")
        Map<String, Object> otherGroup = (Map<String, Object>) second.get("group");
        assertThat(((Number) otherGroup.get("activeEnrollments")).intValue()).isZero();
    }

    @Test
    @DisplayName("El grupo se valida igual al confirmar: si el grupo se desactivó, asignarle el profesor responde GROUP_INACTIVE")
    void elGrupoSeValidaAlConfirmar() {
        jdbc.update("UPDATE discipline_groups SET is_active = false WHERE id = ?", sub16);

        HttpResponse<String> response = assign(staff, sub16, costa, "HEAD");

        Errors.verify(response, 409, "GROUP_INACTIVE");
        assertThat(roles(sub16)).isEmpty();
    }

    // ------------------------------------------------------------------
    //  Desvinculación
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Quitar un ayudante: deja de figurar y el titular no cambia; responde 204")
    void quitarUnAyudante() {
        link(sub14, costa, "HEAD");
        long assistant = link(sub14, ruiz, "ASSISTANT");
        link(sub14, moreno, "ASSISTANT");

        HttpResponse<String> response = staff.delete(URL + "/" + assistant);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
        assertThat(roles(sub14)).containsOnly(Map.entry(costa, "HEAD"), Map.entry(moreno, "ASSISTANT"));
        assertThat(jdbc.queryForObject("SELECT is_active FROM teachers WHERE id = ?", Boolean.class, ruiz)).isTrue();
    }

    @Test
    @DisplayName("Quitar el titular: se acepta, el grupo queda sin titular y ningún ayudante pasa a titular solo")
    void quitarElTitular() {
        long head = link(sub14, costa, "HEAD");
        link(sub14, ruiz, "ASSISTANT");

        HttpResponse<String> response = staff.delete(URL + "/" + head);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
        assertThat(roles(sub14)).containsOnly(Map.entry(ruiz, "ASSISTANT"));
    }

    @Test
    @DisplayName("Profesor desactivado: si sigue asignado, pasarlo a titular responde TEACHER_INACTIVE; desvincularlo se puede")
    void profesorDesactivado() {
        link(sub14, costa, "HEAD");
        long inactive = link(sub14, ruiz, "ASSISTANT");
        jdbc.update("UPDATE teachers SET is_active = false WHERE id = ?", ruiz);

        Errors.verify(staff.post(URL + "/" + inactive + "/make-head", "{}"), 409, "TEACHER_INACTIVE");
        assertThat(roles(sub14)).containsOnly(Map.entry(costa, "HEAD"), Map.entry(ruiz, "ASSISTANT"));

        HttpResponse<String> removed = staff.delete(URL + "/" + inactive);
        assertThat(removed.statusCode()).as(removed.body()).isEqualTo(204);
        assertThat(roles(sub14)).containsOnly(Map.entry(costa, "HEAD"));
    }

    // ------------------------------------------------------------------
    //  Otros
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Un mismo profesor en varios grupos: se acepta, con un rol distinto en cada uno")
    void unMismoProfesorEnVariosGrupos() {
        HttpResponse<String> first = assign(staff, sub14, costa, "HEAD");
        HttpResponse<String> second = assign(staff, sub16, costa, "ASSISTANT");

        assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
        assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
        assertThat(roles(sub14)).containsOnly(Map.entry(costa, "HEAD"));
        assertThat(roles(sub16)).containsOnly(Map.entry(costa, "ASSISTANT"));
    }

    @Test
    @DisplayName("Grupo sin profesores: la ficha del grupo trae la lista vacía")
    void grupoSinProfesores() {
        HttpResponse<String> response = staff.get("/api/discipline-groups/" + sub14 + "/teachers");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(response.body(), "$")).isEmpty();
    }

    @Test
    @DisplayName("Permisos: el contador recibe FORBIDDEN al asignar, pasar a titular y desvincular; el administrador sí puede")
    void permisos() {
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        link(sub14, costa, "HEAD");
        long assistant = link(sub14, ruiz, "ASSISTANT");
        Client accountant = loggedIn("contador@gmail.com");

        Errors.verify(assign(accountant, sub14, moreno, "ASSISTANT"), 403, "FORBIDDEN");
        Errors.verify(accountant.post(URL + "/" + assistant + "/make-head", "{}"), 403, "FORBIDDEN");
        Errors.verify(accountant.delete(URL + "/" + assistant), 403, "FORBIDDEN");
        assertThat(roles(sub14)).containsOnly(Map.entry(costa, "HEAD"), Map.entry(ruiz, "ASSISTANT"));

        HttpResponse<String> admin = assign(loggedIn("admin@gmail.com"), sub14, moreno, "ASSISTANT");
        assertThat(admin.statusCode()).as(admin.body()).isEqualTo(201);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Datos inválidos: sin grupo, sin profesor o sin rol responde VALIDATION_ERROR con esos campos")
    void datosInvalidos() {
        HttpResponse<String> response = staff.post(URL,
                "{\"groupId\": null, \"teacherId\": null, \"role\": null}");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(fields(response)).contains("groupId", "teacherId", "role");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM group_teachers", Integer.class)).isZero();
    }

    @Test
    @DisplayName("Grupo o profesor inexistente: responde 404 GROUP_NOT_FOUND o TEACHER_NOT_FOUND")
    void grupoOProfesorInexistente() {
        Errors.verify(assign(staff, 9999, costa, "HEAD"), 404, "GROUP_NOT_FOUND");
        Errors.verify(assign(staff, sub14, 9999, "HEAD"), 404, "TEACHER_NOT_FOUND");
    }

    @Test
    @DisplayName("Asignación inexistente: pasar a titular o desvincular responde 404 ASSIGNMENT_NOT_FOUND")
    void asignacionInexistente() {
        Errors.verify(staff.post(URL + "/9999/make-head", "{}"), 404, "ASSIGNMENT_NOT_FOUND");
        Errors.verify(staff.delete(URL + "/9999"), 404, "ASSIGNMENT_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no cambia nada")
    void sinSesion() {
        long head = link(sub14, costa, "HEAD");

        Errors.verify(assign(new Client(port), sub14, ruiz, "ASSISTANT"), 401, "UNAUTHENTICATED");
        Errors.verify(new Client(port).delete(URL + "/" + head), 401, "UNAUTHENTICATED");
        assertThat(roles(sub14)).containsOnly(Map.entry(costa, "HEAD"));
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static HttpResponse<String> assign(Client client, long group, long teacher, String role) {
        return client.post(URL, "{\"groupId\": " + group + ", \"teacherId\": " + teacher + ", \"role\": \"" + role
                + "\"}");
    }

    @SuppressWarnings("unchecked")
    private static List<String> fields(HttpResponse<String> response) {
        return (List<String>) JsonPath.read(response.body(), "$.details.fields");
    }

    private static Map<String, Object> rowWithId(List<Map<String, Object>> rows, long id) {
        return rows.stream().filter(row -> ((Number) row.get("id")).longValue() == id).findFirst()
                .orElseThrow(() -> new AssertionError("no está la asignación " + id + " en " + rows));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> teacherOf(Map<String, Object> row) {
        return (Map<String, Object>) row.get("teacher");
    }

    /** Profesor → rol, de las asignaciones del grupo. */
    private Map<Long, String> roles(long group) {
        return jdbc.queryForList("SELECT teacher_id, role::text AS role FROM group_teachers "
                + "WHERE discipline_group_id = ?", group).stream()
                .collect(java.util.stream.Collectors.toMap(row -> ((Number) row.get("teacher_id")).longValue(),
                        row -> (String) row.get("role")));
    }

    private String phoneOf(long teacher) {
        return jdbc.queryForObject("SELECT p.phone FROM teachers t JOIN people p ON p.id = t.person_id "
                + "WHERE t.id = ?", String.class, teacher);
    }

    private String emailOf(long teacher) {
        return jdbc.queryForObject("SELECT p.email FROM teachers t JOIN people p ON p.id = t.person_id "
                + "WHERE t.id = ?", String.class, teacher);
    }

    private long group(String name, boolean active) {
        return jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, min_age, max_age, capacity, "
                + "is_active) VALUES (?, ?, 12, 16, 20, ?) RETURNING id", Long.class, volley, name, active);
    }

    private long teacher(String firstName, String lastName, boolean active) {
        int document = nextDocument++;
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, document_type, "
                + "document_number, birth_date, email, phone) VALUES (?, ?, 'DNI', ?, DATE '1985-05-22', ?, ?) "
                + "RETURNING id", Long.class, firstName, lastName, String.valueOf(document),
                lastName.toLowerCase() + "@correo.com.ar", "351 512-" + document % 10000);
        return jdbc.queryForObject("INSERT INTO teachers (person_id, hired_on, is_active) "
                + "VALUES (?, DATE '2021-03-01', ?) RETURNING id", Long.class, person, active);
    }

    private long link(long group, long teacher, String role) {
        return jdbc.queryForObject("INSERT INTO group_teachers (discipline_group_id, teacher_id, role) "
                + "VALUES (?, ?, CAST(? AS teacher_role)) RETURNING id", Long.class, group, teacher, role);
    }

    /** Un socio inscripto en el grupo; con {@code endedOn} pasada, la inscripción ya terminó. */
    private void enroll(long group, LocalDate endedOn) {
        long category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active) "
                + "VALUES ('Cadete ' || ?, true) RETURNING id", Long.class, nextDocument);
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) "
                + "VALUES ('Socio', ?, DATE '2012-04-10') RETURNING id", Long.class, "N" + nextDocument);
        long member = jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, "
                + "status, joined_on) VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class,
                person, nextDocument++, category);
        jdbc.update("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on) "
                + "VALUES (?, ?, ?, ?)", member, group, Date.valueOf(today.minusMonths(4)),
                endedOn == null ? null : Date.valueOf(endedOn));
    }
}
