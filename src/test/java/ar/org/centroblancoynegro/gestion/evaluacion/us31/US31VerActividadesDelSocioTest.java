package ar.org.centroblancoynegro.gestion.evaluacion.us31;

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
 * Tests ocultos de la US-31 · Ver las actividades de un socio en su ficha.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Las acciones de la pestaña (inscribir, dar de baja, cambiar la tarifa, ir
 * al grupo) son de la pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-31 · Ver las actividades de un socio en su ficha")
class US31VerActividadesDelSocioTest {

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

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (socios, grupos, inscripciones, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, "
                + "billable_concepts RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        category = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES ('Activo', true) RETURNING id", Long.class);
        nextMemberNumber = 3100;
    }

    // ------------------------------------------------------------------
    //  Listado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Actividades vigentes: cada inscripción trae el grupo, su disciplina y desde cuándo; por defecto solo las vigentes")
    void actividadesVigentes() {
        long voley = createDiscipline("Vóley", "tabler:ball-volleyball", "#7E22CE");
        long cadetes = createGroup(voley, "Cadetes B");
        long natacion = createGroup(createDiscipline("Natación", "tabler:swimming", "#1D4ED8"), "Adultos");
        long member = createMember("Marcelo", "Sosa", "ACTIVE");
        createMember("Otro", "Socio", "ACTIVE"); // corre los ids para que no coincidan con los de los grupos
        long enrollment = enroll(member, cadetes, LocalDate.of(2024, 3, 5), null);
        enroll(member, natacion, LocalDate.of(2023, 4, 1), LocalDate.of(2024, 1, 31)); // cerrada

        HttpResponse<String> response = staff.get(enrollments(member));

        assertThat(response.statusCode()).isEqualTo(200);
        List<Map<String, Object>> list = JsonPath.read(response.body(), "$");
        assertThat(list).hasSize(1);
        Map<String, Object> e = list.get(0);
        assertThat(((Number) e.get("id")).longValue()).isEqualTo(enrollment);
        assertThat(e.get("enrolledOn")).isEqualTo("2024-03-05");
        assertThat(e.get("endedOn")).isNull();
        assertThat(e.get("isActive")).isEqualTo(true);
        Map<String, Object> group = (Map<String, Object>) e.get("group");
        assertThat(((Number) group.get("id")).longValue()).isEqualTo(cadetes);
        assertThat(group.get("name")).isEqualTo("Cadetes B");
        Map<String, Object> discipline = (Map<String, Object>) group.get("discipline");
        assertThat(((Number) discipline.get("id")).longValue()).isEqualTo(voley);
        assertThat(discipline.get("name")).isEqualTo("Vóley");
        assertThat(discipline.get("icon")).isEqualTo("tabler:ball-volleyball");
        assertThat((String) discipline.get("colorHex")).isEqualToIgnoringCase("#7E22CE");
    }

    @Test
    @DisplayName("Actividades vigentes: una baja programada para después de hoy sigue vigente y trae su fecha")
    void bajaProgramadaSigueVigente() {
        long group = createGroup(createDiscipline("Vóley", "tabler:ball-volleyball", "#7E22CE"), "Cadetes B");
        long member = createMember("Marcelo", "Sosa", "ACTIVE");
        enroll(member, group, LocalDate.of(2024, 3, 5), today.plusDays(1));

        List<Map<String, Object>> list = JsonPath.read(staff.get(enrollments(member)).body(), "$");

        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("isActive")).isEqualTo(true);
        assertThat(list.get(0).get("endedOn")).isEqualTo(today.plusDays(1).toString());
    }

    @Test
    @DisplayName("Socio sin actividades: responde 200 con la lista vacía")
    void socioSinActividades() {
        long member = createMember("Marcelo", "Sosa", "ACTIVE");
        long other = createMember("Otro", "Socio", "ACTIVE");
        enroll(other, createGroup(createDiscipline("Vóley", "tabler:ball-volleyball", "#7E22CE"), "Cadetes B"),
                LocalDate.of(2024, 3, 5), null);

        HttpResponse<String> response = staff.get(enrollments(member));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(response.body(), "$")).isEmpty();
    }

    @Test
    @DisplayName("Ver las anteriores: con includeClosed vienen también las cerradas, con su fecha de cierre; la que cierra hoy ya está cerrada")
    void verLasAnteriores() {
        long discipline = createDiscipline("Básquet", "tabler:ball-basketball", "#C2410C");
        long infantiles = createGroup(discipline, "Infantiles A");
        long mayores = createGroup(discipline, "Mayores");
        long member = createMember("Marcelo", "Sosa", "ACTIVE");
        long closed = enroll(member, infantiles, LocalDate.of(2022, 3, 10), LocalDate.of(2024, 2, 28));
        long endsToday = enroll(member, mayores, LocalDate.of(2024, 3, 1), today);

        List<Map<String, Object>> list = JsonPath.read(staff.get(enrollments(member) + "?includeClosed=true").body(), "$");

        assertThat(list).hasSize(2);
        Map<String, Object> c = byId(list, closed);
        assertThat(c.get("isActive")).isEqualTo(false);
        assertThat(c.get("endedOn")).isEqualTo("2024-02-28");
        Map<String, Object> t = byId(list, endsToday);
        assertThat(t.get("isActive")).isEqualTo(false);
        assertThat(t.get("endedOn")).isEqualTo(today.toString());
        assertThat((List<Object>) JsonPath.read(staff.get(enrollments(member)).body(), "$")).isEmpty();
    }

    @Test
    @DisplayName("Una actividad que dejó y retomó: el mismo grupo aparece dos veces, una por cada inscripción")
    void dejoYRetomo() {
        long group = createGroup(createDiscipline("Fútbol", "tabler:ball-football", "#15803D"), "Primera local");
        long member = createMember("Marcelo", "Sosa", "ACTIVE");
        long first = enroll(member, group, LocalDate.of(2023, 3, 1), LocalDate.of(2024, 11, 30));
        long second = enroll(member, group, LocalDate.of(2025, 3, 1), null);

        List<Map<String, Object>> list = JsonPath.read(staff.get(enrollments(member) + "?includeClosed=true").body(), "$");

        assertThat(list).hasSize(2);
        assertThat(byId(list, first).get("enrolledOn")).isEqualTo("2023-03-01");
        assertThat(byId(list, first).get("endedOn")).isEqualTo("2024-11-30");
        assertThat(byId(list, second).get("enrolledOn")).isEqualTo("2025-03-01");
        assertThat(byId(list, second).get("isActive")).isEqualTo(true);
        assertThat(list).extracting(e -> ((Number) ((Map<String, Object>) e.get("group")).get("id")).longValue())
                .containsOnly(group);
    }

    @Test
    @DisplayName("Orden: primero las vigentes y después las cerradas, y en cada parte la más reciente arriba")
    void orden() {
        long discipline = createDiscipline("Vóley", "tabler:ball-volleyball", "#7E22CE");
        long member = createMember("Marcelo", "Sosa", "ACTIVE");
        long closedOld = enroll(member, createGroup(discipline, "A"), LocalDate.of(2021, 3, 1), LocalDate.of(2022, 1, 1));
        long activeOld = enroll(member, createGroup(discipline, "B"), LocalDate.of(2022, 3, 1), null);
        long closedNew = enroll(member, createGroup(discipline, "C"), LocalDate.of(2025, 3, 1), LocalDate.of(2025, 9, 1));
        long activeNew = enroll(member, createGroup(discipline, "D"), LocalDate.of(2024, 3, 1), today.plusDays(10));

        String body = staff.get(enrollments(member) + "?includeClosed=true").body();

        assertThat((List<Integer>) JsonPath.read(body, "$[*].id")).extracting(Integer::longValue)
                .containsExactly(activeNew, activeOld, closedNew, closedOld);
        assertThat((List<Integer>) JsonPath.read(staff.get(enrollments(member)).body(), "$[*].id"))
                .extracting(Integer::longValue).containsExactly(activeNew, activeOld);
    }

    @Test
    @DisplayName("Socio inactivo: sus actividades se pueden ver igual")
    void socioInactivo() {
        long group = createGroup(createDiscipline("Fútbol", "tabler:ball-football", "#15803D"), "Primera local");
        long member = createMember("Marcelo", "Sosa", "INACTIVE");
        long closed = enroll(member, group, LocalDate.of(2023, 3, 1), LocalDate.of(2024, 11, 30));

        HttpResponse<String> response = staff.get(enrollments(member) + "?includeClosed=true");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((List<Integer>) JsonPath.read(response.body(), "$[*].id")).extracting(Integer::longValue)
                .containsExactly(closed);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede ver las actividades, el administrador sí")
    void soloSecretariaYAdministrador() {
        long member = createMember("Marcelo", "Sosa", "ACTIVE");
        enroll(member, createGroup(createDiscipline("Vóley", "tabler:ball-volleyball", "#7E22CE"), "Cadetes B"),
                LocalDate.of(2024, 3, 5), null);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").get(enrollments(member)), 403, "FORBIDDEN");
        HttpResponse<String> admin = loggedIn("admin@gmail.com").get(enrollments(member));
        assertThat(admin.statusCode()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(admin.body(), "$")).hasSize(1);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Socio inexistente: responde 404 MEMBER_NOT_FOUND")
    void socioInexistente() {
        Errors.verify(staff.get(enrollments(9999)), 404, "MEMBER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        long member = createMember("Marcelo", "Sosa", "ACTIVE");

        Errors.verify(new Client(port).get(enrollments(member)), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String enrollments(long memberId) {
        return "/api/members/" + memberId + "/enrollments";
    }

    private Map<String, Object> byId(List<Map<String, Object>> list, long id) {
        List<Map<String, Object>> found = list.stream().filter(e -> ((Number) e.get("id")).longValue() == id).toList();
        assertThat(found).as("la inscripción %d en la respuesta", id).hasSize(1);
        return found.get(0);
    }

    private long createDiscipline(String name, String icon, String colorHex) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) VALUES (?, ?, ?, true) RETURNING id",
                Long.class, name, icon, colorHex);
    }

    private long createGroup(long disciplineId, String name) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, is_active) VALUES (?, ?, true) RETURNING id",
                Long.class, disciplineId, name);
    }

    private long createMember(String firstName, String lastName, String status) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, DATE '1985-01-01') RETURNING id",
                Long.class, firstName, lastName);
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on, left_on) "
                        + "VALUES (?, ?, ?, CAST(? AS member_status), DATE '2016-04-03', "
                        + "CASE WHEN ? = 'INACTIVE' THEN DATE '2025-06-30' END) RETURNING id",
                Long.class, person, nextMemberNumber++, category, status, status);
    }

    private long enroll(long memberId, long groupId, LocalDate enrolledOn, LocalDate endedOn) {
        return jdbc.queryForObject(
                "INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on) "
                        + "VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, memberId, groupId, Date.valueOf(enrolledOn), endedOn == null ? null : Date.valueOf(endedOn));
    }
}
