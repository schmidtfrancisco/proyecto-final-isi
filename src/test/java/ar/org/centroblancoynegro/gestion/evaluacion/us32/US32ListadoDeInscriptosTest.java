package ar.org.centroblancoynegro.gestion.evaluacion.us32;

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
 * Tests ocultos de la US-32 · Ver el listado de inscriptos en un grupo.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Ir al socio, las acciones y el vacío sin tabla son de la pantalla y van en
 * la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-32 · Ver el listado de inscriptos en un grupo")
class US32ListadoDeInscriptosTest {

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

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, inscripciones, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, member_categories, disciplines "
                + "RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        category = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES ('Activo mayor', true) RETURNING id", Long.class);
        natacion = createDiscipline("Natación", true);
        nextMemberNumber = 3200;
    }

    // ------------------------------------------------------------------
    //  Qué se ve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado por defecto: solo las inscripciones activas del grupo; no las cerradas, ni la que cierra hoy, ni las de otro grupo")
    void listadoPorDefecto() {
        long group = createGroup(natacion, "Pre-competitivo", true);
        long other = createGroup(natacion, "Escuelita", true);
        long acosta = enroll(group, createMember("Mario", "Acosta"), LocalDate.of(2026, 3, 2), null);
        long medina = enroll(group, createMember("Luis", "Medina"), LocalDate.of(2026, 3, 9), null);
        enroll(group, createMember("Carla", "Benitez"), LocalDate.of(2025, 3, 1), today.minusMonths(1));
        enroll(group, createMember("Paula", "Ledesma"), LocalDate.of(2025, 3, 1), today);
        enroll(other, createMember("Rosa", "Quiroga"), LocalDate.of(2026, 3, 1), null);

        HttpResponse<String> response = staff.get(enrollments(group));

        assertThat(response.statusCode()).isEqualTo(200);
        List<Map<String, Object>> list = JsonPath.read(response.body(), "$");
        assertThat(list).extracting(e -> ((Number) e.get("id")).longValue()).containsExactlyInAnyOrder(acosta, medina);
        assertThat(list).allSatisfy(e -> assertThat(e.get("isActive")).isEqualTo(true));
    }

    @Test
    @DisplayName("Datos de cada inscripto: nombre, apellido, número de socio y fecha de inscripción")
    void datosDeCadaInscripto() {
        long group = createGroup(natacion, "Pre-competitivo", true);
        long member = createMember("Juana", "Peralta");
        long enrollment = enroll(group, member, LocalDate.of(2026, 3, 14), null);

        List<Map<String, Object>> list = JsonPath.read(staff.get(enrollments(group)).body(), "$");

        assertThat(list).hasSize(1);
        Map<String, Object> item = list.get(0);
        assertThat(((Number) item.get("id")).longValue()).isEqualTo(enrollment);
        assertThat(item.get("enrolledOn")).isEqualTo("2026-03-14");
        assertThat(item.get("endedOn")).isNull();
        assertThat(item.get("isActive")).isEqualTo(true);
        Map<String, Object> m = (Map<String, Object>) item.get("member");
        assertThat(((Number) m.get("id")).longValue()).isEqualTo(member);
        assertThat(((Number) m.get("memberNumber")).intValue()).isEqualTo(3200);
        assertThat(m.get("firstName")).isEqualTo("Juana");
        assertThat(m.get("lastName")).isEqualTo("Peralta");
    }

    @Test
    @DisplayName("Orden: los activos por apellido y nombre, sin importar el orden de inscripción")
    void orden() {
        long group = createGroup(natacion, "Pre-competitivo", true);
        enroll(group, createMember("Juan", "Sosa"), LocalDate.of(2026, 3, 1), null);
        enroll(group, createMember("Mario", "Acosta"), LocalDate.of(2026, 3, 2), null);
        enroll(group, createMember("Ana", "Sosa"), LocalDate.of(2026, 3, 3), null);
        enroll(group, createMember("Luis", "Medina"), LocalDate.of(2026, 3, 4), null);

        List<Map<String, Object>> list = JsonPath.read(staff.get(enrollments(group)).body(), "$");

        assertThat(list).extracting(US32ListadoDeInscriptosTest::fullName)
                .containsExactly("Acosta, Mario", "Medina, Luis", "Sosa, Ana", "Sosa, Juan");
    }

    @Test
    @DisplayName("Orden con las cerradas: primero los activos por apellido y nombre, después las cerradas, también por apellido y nombre")
    void ordenConLasCerradas() {
        long group = createGroup(natacion, "Pre-competitivo", true);
        enroll(group, createMember("Juan", "Sosa"), LocalDate.of(2026, 3, 1), null);
        enroll(group, createMember("Carla", "Benitez"), LocalDate.of(2025, 3, 1), LocalDate.of(2025, 11, 30));
        enroll(group, createMember("Luis", "Medina"), LocalDate.of(2026, 3, 4), null);
        enroll(group, createMember("Mario", "Acosta"), LocalDate.of(2024, 3, 1), LocalDate.of(2024, 12, 15));
        enroll(group, createMember("Ana", "Zalazar"), LocalDate.of(2025, 3, 1), LocalDate.of(2025, 6, 30));

        List<Map<String, Object>> list = JsonPath.read(staff.get(enrollments(group) + "?includeClosed=true").body(), "$");

        assertThat(list).extracting(US32ListadoDeInscriptosTest::fullName)
                .containsExactly("Medina, Luis", "Sosa, Juan", "Acosta, Mario", "Benitez, Carla", "Zalazar, Ana");
    }

    @Test
    @DisplayName("Grupo sin inscriptos: lista vacía, también si todas sus inscripciones están cerradas")
    void grupoSinInscriptos() {
        long empty = createGroup(natacion, "Pre-competitivo", true);
        long onlyClosed = createGroup(natacion, "Escuelita", true);
        enroll(onlyClosed, createMember("Carla", "Benitez"), LocalDate.of(2025, 3, 1), LocalDate.of(2025, 11, 30));

        HttpResponse<String> response = staff.get(enrollments(empty));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(response.body(), "$")).isEmpty();
        assertThat((List<Object>) JsonPath.read(staff.get(enrollments(onlyClosed)).body(), "$")).isEmpty();
    }

    @Test
    @DisplayName("Ver las bajas: con includeClosed vienen también las cerradas, con su fecha de cierre y marcadas como no activas")
    void verLasBajas() {
        long group = createGroup(natacion, "Pre-competitivo", true);
        long active = enroll(group, createMember("Luis", "Medina"), LocalDate.of(2026, 3, 4), null);
        long closed = enroll(group, createMember("Carla", "Benitez"), LocalDate.of(2025, 3, 1), LocalDate.of(2025, 11, 30));
        long closesToday = enroll(group, createMember("Paula", "Ledesma"), LocalDate.of(2025, 3, 1), today);

        for (String query : List.of("?includeClosed=true", "?includeClosed")) {
            List<Map<String, Object>> list = JsonPath.read(staff.get(enrollments(group) + query).body(), "$");

            assertThat(list).as(query).extracting(e -> ((Number) e.get("id")).longValue())
                    .containsExactlyInAnyOrder(active, closed, closesToday);
            assertThat(byId(list, closed).get("endedOn")).isEqualTo("2025-11-30");
            assertThat(byId(list, closed).get("isActive")).isEqualTo(false);
            assertThat(byId(list, closesToday).get("endedOn")).isEqualTo(today.toString());
            assertThat(byId(list, closesToday).get("isActive")).isEqualTo(false);
            assertThat(byId(list, active).get("isActive")).isEqualTo(true);
        }
    }

    @Test
    @DisplayName("Baja programada: con la baja en una fecha futura sigue entre los activos, con su fecha de baja")
    void bajaProgramada() {
        long group = createGroup(natacion, "Pre-competitivo", true);
        long scheduled = enroll(group, createMember("Diego", "Avalos"), LocalDate.of(2026, 3, 4), today.plusDays(1));

        List<Map<String, Object>> list = JsonPath.read(staff.get(enrollments(group)).body(), "$");

        assertThat(list).hasSize(1);
        assertThat(((Number) list.get(0).get("id")).longValue()).isEqualTo(scheduled);
        assertThat(list.get(0).get("isActive")).isEqualTo(true);
        assertThat(list.get(0).get("endedOn")).isEqualTo(today.plusDays(1).toString());
    }

    @Test
    @DisplayName("Un socio que se fue y volvió: aparece una vez por inscripción; la activa primero y sus cerradas de la más reciente a la más vieja")
    void unSocioQueSeFueYVolvio() {
        long group = createGroup(natacion, "Pre-competitivo", true);
        long member = createMember("Juana", "Peralta");
        long oldest = enroll(group, member, LocalDate.of(2022, 3, 1), LocalDate.of(2022, 12, 1));
        long current = enroll(group, member, LocalDate.of(2026, 3, 14), null);
        long previous = enroll(group, member, LocalDate.of(2025, 2, 5), LocalDate.of(2025, 11, 30));

        List<Map<String, Object>> withClosed = JsonPath.read(
                staff.get(enrollments(group) + "?includeClosed=true").body(), "$");
        List<Map<String, Object>> onlyActive = JsonPath.read(staff.get(enrollments(group)).body(), "$");

        assertThat(withClosed).extracting(e -> ((Number) e.get("id")).longValue())
                .containsExactly(current, previous, oldest);
        assertThat(byId(withClosed, previous).get("enrolledOn")).isEqualTo("2025-02-05");
        assertThat(byId(withClosed, previous).get("endedOn")).isEqualTo("2025-11-30");
        assertThat(onlyActive).extracting(e -> ((Number) e.get("id")).longValue()).containsExactly(current);
    }

    @Test
    @DisplayName("Total: la cantidad de activos del listado coincide con la ocupación de la ficha del grupo")
    void total() {
        long group = createGroup(natacion, "Pre-competitivo", true);
        enroll(group, createMember("Mario", "Acosta"), LocalDate.of(2026, 3, 2), null);
        enroll(group, createMember("Luis", "Medina"), LocalDate.of(2026, 3, 9), null);
        enroll(group, createMember("Diego", "Avalos"), LocalDate.of(2026, 3, 4), today.plusDays(20));
        enroll(group, createMember("Carla", "Benitez"), LocalDate.of(2025, 3, 1), today.minusMonths(1));
        enroll(group, createMember("Paula", "Ledesma"), LocalDate.of(2025, 3, 1), today);

        List<Map<String, Object>> list = JsonPath.read(staff.get(enrollments(group)).body(), "$");
        HttpResponse<String> profile = staff.get("/api/discipline-groups/" + group);

        assertThat(list).hasSize(3);
        assertThat(profile.statusCode()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(profile.body(), "$.activeEnrollments")).intValue()).isEqualTo(list.size());
    }

    @Test
    @DisplayName("Grupo inactivo o de una disciplina desactivada: el listado responde igual, con sus inscriptos")
    void grupoInactivo() {
        long inactive = createGroup(natacion, "Pre-competitivo", false);
        long ofInactiveDiscipline = createGroup(createDiscipline("Tenis", false), "Iniciación", true);
        long a = enroll(inactive, createMember("Mario", "Acosta"), LocalDate.of(2026, 3, 2), null);
        long b = enroll(ofInactiveDiscipline, createMember("Luis", "Medina"), LocalDate.of(2026, 3, 9), null);

        HttpResponse<String> first = staff.get(enrollments(inactive));
        HttpResponse<String> second = staff.get(enrollments(ofInactiveDiscipline));

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(first.body(), "$[0].id")).longValue()).isEqualTo(a);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(second.body(), "$[0].id")).longValue()).isEqualTo(b);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Permisos: el contador no puede ver el listado, el administrador sí")
    void permisos() {
        long group = createGroup(natacion, "Pre-competitivo", true);
        enroll(group, createMember("Mario", "Acosta"), LocalDate.of(2026, 3, 2), null);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").get(enrollments(group)), 403, "FORBIDDEN");
        HttpResponse<String> admin = loggedIn("admin@gmail.com").get(enrollments(group));
        assertThat(admin.statusCode()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(admin.body(), "$")).hasSize(1);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("includeClosed=false: solo las activas, igual que sin el parámetro")
    void includeClosedFalse() {
        long group = createGroup(natacion, "Pre-competitivo", true);
        long active = enroll(group, createMember("Luis", "Medina"), LocalDate.of(2026, 3, 4), null);
        enroll(group, createMember("Carla", "Benitez"), LocalDate.of(2025, 3, 1), LocalDate.of(2025, 11, 30));

        List<Map<String, Object>> list = JsonPath.read(staff.get(enrollments(group) + "?includeClosed=false").body(), "$");

        assertThat(list).extracting(e -> ((Number) e.get("id")).longValue()).containsExactly(active);
    }

    @Test
    @DisplayName("includeClosed inválido: un valor que no es true ni false responde VALIDATION_ERROR")
    void includeClosedInvalido() {
        long group = createGroup(natacion, "Pre-competitivo", true);

        HttpResponse<String> response = staff.get(enrollments(group) + "?includeClosed=si");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("includeClosed");
    }

    @Test
    @DisplayName("Grupo inexistente: responde 404 GROUP_NOT_FOUND")
    void grupoInexistente() {
        Errors.verify(staff.get(enrollments(9999)), 404, "GROUP_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: el listado responde 401 UNAUTHENTICATED")
    void sinSesion() {
        long group = createGroup(natacion, "Pre-competitivo", true);

        Errors.verify(new Client(port).get(enrollments(group)), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String enrollments(long groupId) {
        return "/api/discipline-groups/" + groupId + "/enrollments";
    }

    private static String fullName(Map<String, Object> enrollment) {
        Map<String, Object> member = (Map<String, Object>) enrollment.get("member");
        return member.get("lastName") + ", " + member.get("firstName");
    }

    private Map<String, Object> byId(List<Map<String, Object>> list, long id) {
        List<Map<String, Object>> found = list.stream().filter(e -> ((Number) e.get("id")).longValue() == id).toList();
        assertThat(found).as("la inscripción %d en la respuesta", id).hasSize(1);
        return found.get(0);
    }

    private long createDiscipline(String name, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) VALUES (?, 'tabler:ball', '#1D4ED8', ?) "
                        + "RETURNING id", Long.class, name, active);
    }

    private long createGroup(long disciplineId, String name, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, capacity, is_active) VALUES (?, ?, 20, ?) RETURNING id",
                Long.class, disciplineId, name, active);
    }

    private long createMember(String firstName, String lastName) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, DATE '2014-01-01') RETURNING id",
                Long.class, firstName, lastName);
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id",
                Long.class, person, nextMemberNumber++, category);
    }

    private long enroll(long groupId, long memberId, LocalDate enrolledOn, LocalDate endedOn) {
        return jdbc.queryForObject(
                "INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on) VALUES (?, ?, ?, ?) "
                        + "RETURNING id",
                Long.class, memberId, groupId, Date.valueOf(enrolledOn), endedOn == null ? null : Date.valueOf(endedOn));
    }
}
