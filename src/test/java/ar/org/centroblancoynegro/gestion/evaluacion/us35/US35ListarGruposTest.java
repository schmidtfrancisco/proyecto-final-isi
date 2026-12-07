package ar.org.centroblancoynegro.gestion.evaluacion.us35;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.net.http.HttpResponse;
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
 * Tests ocultos de la US-35 · Buscar y listar grupos de disciplinas.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Ir al grupo" y "Acciones disponibles"
 * son de la pantalla y van en la lista de verificación del frontend.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-35 · Buscar y listar grupos de disciplinas")
class US35ListarGruposTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    /** Categoría de los socios que se inscriben en los grupos. */
    long category;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (grupos, profesores, socios, inscripciones, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "disciplines, billing_periods RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        category = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES ('Activo', true) RETURNING id", Long.class);
        nextMemberNumber = 3500;
    }

    // ------------------------------------------------------------------
    //  Listado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado por defecto: solo los grupos activos de disciplinas activas")
    void listadoPorDefecto() {
        long voley = createDiscipline("Vóley", true);
        long hockey = createDiscipline("Hockey", false);
        createGroup(voley, "Sub-14", true, null, null, null, null);
        createGroup(voley, "Mayores mixto", false, null, null, null, null);
        createGroup(hockey, "Damas", false, null, null, null, null);

        HttpResponse<String> response = staff.get("/api/discipline-groups");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(names(response.body())).containsExactly("Sub-14");
    }

    @Test
    @DisplayName("Datos de cada grupo: nombre, disciplina, profesor principal, rango de edad y ocupación")
    void datosDeCadaGrupo() {
        long natacion = createDiscipline("Natación", true);
        long escuelita = createGroup(natacion, "Escuelita inicial", true, 5, 8, "MIXED", 12);
        long libre = createGroup(natacion, "Libre adultos", true, null, null, null, null);
        assign(escuelita, createTeacher("Vanina", "Ruiz"), "HEAD");
        assign(escuelita, createTeacher("Hernán", "Costa"), "ASSISTANT");
        assign(libre, createTeacher("Lucía", "Ferrer"), "ASSISTANT"); // solo ayudante: no hay principal
        enroll(escuelita, null);
        enroll(escuelita, null);

        String body = staff.get("/api/discipline-groups").body();

        Map<String, Object> e = findByName(body, "Escuelita inicial");
        assertThat(((Number) e.get("id")).longValue()).isEqualTo(escuelita);
        Map<String, Object> discipline = (Map<String, Object>) e.get("discipline");
        assertThat(((Number) discipline.get("id")).longValue()).isEqualTo(natacion);
        assertThat(discipline.get("name")).isEqualTo("Natación");
        assertThat(discipline.get("icon")).isEqualTo("tabler:swimming");
        assertThat((String) discipline.get("colorHex")).isEqualToIgnoringCase("#1D4ED8");
        assertThat(discipline.get("isActive")).isEqualTo(true);
        assertThat(((Number) e.get("minAge")).intValue()).isEqualTo(5);
        assertThat(((Number) e.get("maxAge")).intValue()).isEqualTo(8);
        assertThat(e.get("gender")).isEqualTo("MIXED");
        assertThat(((Number) e.get("capacity")).intValue()).isEqualTo(12);
        assertThat(((Number) e.get("activeEnrollments")).intValue()).isEqualTo(2);
        assertThat(e.get("isActive")).isEqualTo(true);
        Map<String, Object> teacher = (Map<String, Object>) e.get("headTeacher");
        assertThat(teacher.get("firstName")).isEqualTo("Vanina");
        assertThat(teacher.get("lastName")).isEqualTo("Ruiz");

        Map<String, Object> l = findByName(body, "Libre adultos");
        assertThat(l.get("minAge")).isNull();
        assertThat(l.get("maxAge")).isNull();
        assertThat(l.get("gender")).isNull();
        assertThat(l.get("capacity")).isNull();
        assertThat(((Number) l.get("activeEnrollments")).intValue()).isZero();
        assertThat(l.get("headTeacher")).isNull();
    }

    @Test
    @DisplayName("Datos de cada grupo: el id del profesor principal es el de la tabla de profesores")
    void idDelProfesorPrincipal() {
        long voley = createDiscipline("Vóley", true);
        long group = createGroup(voley, "Sub-14", true, null, null, null, null);
        createPerson("Otra", "Persona"); // corre los ids de personas para que no coincidan
        long teacher = createTeacher("Lucía", "Ferrer");
        assign(group, teacher, "HEAD");

        Map<String, Object> g = findByName(staff.get("/api/discipline-groups").body(), "Sub-14");

        assertThat(((Number) ((Map<String, Object>) g.get("headTeacher")).get("id")).longValue()).isEqualTo(teacher);
    }

    @Test
    @DisplayName("Orden: agrupados por disciplina, por nombre, y por nombre dentro de cada una")
    void orden() {
        long voley = createDiscipline("Vóley", true);
        long ajedrez = createDiscipline("Ajedrez", true);
        long natacion = createDiscipline("Natación", true);
        createGroup(voley, "Sub-16", true, null, null, null, null);
        createGroup(natacion, "Pre-competitivo", true, null, null, null, null);
        createGroup(voley, "Mayores", true, null, null, null, null);
        createGroup(ajedrez, "Taller", true, null, null, null, null);
        createGroup(natacion, "Escuelita", true, null, null, null, null);

        String body = staff.get("/api/discipline-groups").body();

        assertThat(names(body)).containsExactly("Taller", "Escuelita", "Pre-competitivo", "Mayores", "Sub-16");
    }

    @Test
    @DisplayName("Buscar por nombre: parte del nombre, sin importar mayúsculas")
    void buscarPorNombre() {
        long voley = createDiscipline("Vóley", true);
        long hockey = createDiscipline("Hockey", true);
        createGroup(voley, "Sub-14 femenino", true, null, null, null, null);
        createGroup(voley, "Mayores", true, null, null, null, null);
        createGroup(hockey, "SUB-14 mixto", true, null, null, null, null);

        String body = staff.get("/api/discipline-groups?search=sub-14").body();

        assertThat(names(body)).containsExactly("SUB-14 mixto", "Sub-14 femenino");
    }

    @Test
    @DisplayName("Filtrar por disciplina: solo sus grupos")
    void filtrarPorDisciplina() {
        long voley = createDiscipline("Vóley", true);
        long hockey = createDiscipline("Hockey", true);
        createGroup(voley, "Sub-14", true, null, null, null, null);
        createGroup(voley, "Mayores", true, null, null, null, null);
        createGroup(hockey, "Damas", true, null, null, null, null);

        String body = staff.get("/api/discipline-groups?disciplineId=" + voley).body();

        assertThat(names(body)).containsExactly("Mayores", "Sub-14");
    }

    @Test
    @DisplayName("Filtrar por género: solo ese género, y los que no tienen género no aparecen")
    void filtrarPorGenero() {
        long voley = createDiscipline("Vóley", true);
        createGroup(voley, "Sub-14 femenino", true, null, null, "FEMALE", null);
        createGroup(voley, "Sub-16 masculino", true, null, null, "MALE", null);
        createGroup(voley, "Mayores mixto", true, null, null, "MIXED", null);
        createGroup(voley, "Recreativo", true, null, null, null, null);

        String body = staff.get("/api/discipline-groups?gender=FEMALE").body();

        assertThat(names(body)).containsExactly("Sub-14 femenino");
        assertThat(names(staff.get("/api/discipline-groups?gender=MIXED").body())).containsExactly("Mayores mixto");
    }

    @Test
    @DisplayName("Filtrar por disponibilidad: con inscriptos activos menos que el cupo, o sin cupo")
    void filtrarPorDisponibilidad() {
        long voley = createDiscipline("Vóley", true);
        long conLugar = createGroup(voley, "Con lugar", true, null, null, null, 3);
        long completo = createGroup(voley, "Completo", true, null, null, null, 2);
        long excedido = createGroup(voley, "Excedido", true, null, null, null, 1);
        long sinCupo = createGroup(voley, "Sin cupo", true, null, null, null, null);
        enroll(conLugar, null);
        enroll(conLugar, null);
        enroll(completo, null);
        enroll(completo, null);
        enroll(excedido, null);
        enroll(excedido, null);
        for (int i = 0; i < 5; i++) {
            enroll(sinCupo, null);
        }

        String body = staff.get("/api/discipline-groups?withCapacity=true").body();

        assertThat(names(body)).containsExactly("Con lugar", "Sin cupo");
    }

    @Test
    @DisplayName("Filtrar por disponibilidad: las inscripciones terminadas no ocupan lugar")
    void disponibilidadConBajas() {
        long voley = createDiscipline("Vóley", true);
        long group = createGroup(voley, "Sub-14", true, null, null, null, 2);
        enroll(group, null);
        enroll(group, today.minusDays(10)); // ya terminó: deja lugar

        String body = staff.get("/api/discipline-groups?withCapacity=true").body();

        assertThat(names(body)).containsExactly("Sub-14");
    }

    @Test
    @DisplayName("Combinar filtros: disciplina, género y búsqueda a la vez")
    void combinarFiltros() {
        long voley = createDiscipline("Vóley", true);
        long hockey = createDiscipline("Hockey", true);
        createGroup(voley, "Sub-14 femenino", true, null, null, "FEMALE", null);
        createGroup(voley, "Sub-16 femenino", true, null, null, "FEMALE", null);
        createGroup(voley, "Sub-14 masculino", true, null, null, "MALE", null);
        createGroup(hockey, "Sub-14 damas", true, null, null, "FEMALE", null);

        String both = staff.get("/api/discipline-groups?disciplineId=" + voley + "&gender=FEMALE").body();
        String all = staff.get("/api/discipline-groups?disciplineId=" + voley + "&gender=FEMALE&search=14").body();

        assertThat(names(both)).containsExactly("Sub-14 femenino", "Sub-16 femenino");
        assertThat(names(all)).containsExactly("Sub-14 femenino");
    }

    @Test
    @DisplayName("Sin resultados: responde 200 con la lista vacía")
    void sinResultados() {
        long voley = createDiscipline("Vóley", true);
        createGroup(voley, "Sub-14", true, null, null, null, null);

        HttpResponse<String> response = staff.get("/api/discipline-groups?search=sub-9");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(names(response.body())).isEmpty();
    }

    @Test
    @DisplayName("Ver los inactivos: suma los grupos desactivados y los de disciplinas inactivas, marcados")
    void verLosInactivos() {
        long voley = createDiscipline("Vóley", true);
        long hockey = createDiscipline("Hockey", false);
        createGroup(voley, "Sub-14", true, null, null, null, null);
        createGroup(voley, "Mayores mixto", false, null, null, null, null);
        createGroup(hockey, "Damas", false, null, null, null, null);

        String body = staff.get("/api/discipline-groups?includeInactive=true").body();

        assertThat(names(body)).containsExactly("Damas", "Mayores mixto", "Sub-14");
        assertThat(findByName(body, "Mayores mixto").get("isActive")).isEqualTo(false);
        assertThat(findByName(body, "Sub-14").get("isActive")).isEqualTo(true);
        Map<String, Object> damas = findByName(body, "Damas");
        assertThat(((Map<String, Object>) damas.get("discipline")).get("isActive")).isEqualTo(false);
    }

    @Test
    @DisplayName("La ocupación cuenta solo las activas: sin fecha de fin o con fecha de fin posterior a hoy")
    void ocupacionCuentaSoloLasActivas() {
        long voley = createDiscipline("Vóley", true);
        long group = createGroup(voley, "Sub-14", true, null, null, null, 16);
        enroll(group, null);
        enroll(group, today.plusDays(15)); // termina más adelante: sigue activa
        enroll(group, today.minusDays(1)); // terminó ayer: no cuenta
        enroll(group, today.minusMonths(6)); // terminó hace tiempo: no cuenta

        Map<String, Object> g = findByName(staff.get("/api/discipline-groups").body(), "Sub-14");

        assertThat(((Number) g.get("activeEnrollments")).intValue()).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede ver el listado, el administrador sí")
    void soloSecretariaYAdministrador() {
        long voley = createDiscipline("Vóley", true);
        createGroup(voley, "Sub-14", true, null, null, null, null);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").get("/api/discipline-groups"), 403, "FORBIDDEN");
        HttpResponse<String> admin = loggedIn("admin@gmail.com").get("/api/discipline-groups");
        assertThat(admin.statusCode()).isEqualTo(200);
        assertThat(names(admin.body())).containsExactly("Sub-14");
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Filtro inválido: un género que no existe responde 400 VALIDATION_ERROR")
    void filtroInvalido() {
        HttpResponse<String> response = staff.get("/api/discipline-groups?gender=OTRO");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("gender");
    }

    @Test
    @DisplayName("Sin sesión: el listado responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get("/api/discipline-groups"), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private List<String> names(String body) {
        return JsonPath.read(body, "$[*].name");
    }

    private Map<String, Object> findByName(String body, String name) {
        List<Map<String, Object>> found = JsonPath.read(body, "$[?(@.name == '" + name + "')]");
        assertThat(found).as("el grupo «%s» en el listado", name).hasSize(1);
        return found.get(0);
    }

    private long createDiscipline(String name, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) "
                        + "VALUES (?, 'tabler:swimming', '#1D4ED8', ?) RETURNING id",
                Long.class, name, active);
    }

    private long createGroup(long disciplineId, String name, boolean active, Integer minAge, Integer maxAge,
            String gender, Integer capacity) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, is_active, min_age, max_age, gender, capacity) "
                        + "VALUES (?, ?, ?, ?, ?, CAST(? AS group_gender), ?) RETURNING id",
                Long.class, disciplineId, name, active, minAge, maxAge, gender, capacity);
    }

    private long createPerson(String firstName, String lastName) {
        return jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES (?, ?) RETURNING id",
                Long.class, firstName, lastName);
    }

    /** Crea la persona y la registra como profesor. Devuelve el id del profesor. */
    private long createTeacher(String firstName, String lastName) {
        long person = createPerson(firstName, lastName);
        return jdbc.queryForObject("INSERT INTO teachers (person_id) VALUES (?) RETURNING id", Long.class, person);
    }

    private void assign(long groupId, long teacherId, String role) {
        jdbc.update("INSERT INTO group_teachers (discipline_group_id, teacher_id, role) "
                + "VALUES (?, ?, CAST(? AS teacher_role))", groupId, teacherId, role);
    }

    /** Inscribe un socio nuevo en el grupo. Con {@code endedOn} nulo, la inscripción no tiene fin. */
    private void enroll(long groupId, LocalDate endedOn) {
        int number = nextMemberNumber++;
        long person = createPerson("Socio", "Número " + number);
        long member = jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id",
                Long.class, person, number, category);
        jdbc.update("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on) "
                        + "VALUES (?, ?, DATE '2025-01-01', ?)",
                member, groupId, endedOn == null ? null : java.sql.Date.valueOf(endedOn));
    }
}
