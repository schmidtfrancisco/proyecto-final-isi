package ar.org.centroblancoynegro.gestion.evaluacion.us28;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.net.http.HttpResponse;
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
 * Tests ocultos de la US-28 · Listar profesores con su grupo.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Ir al profesor", "Ir al grupo" y
 * "Acciones disponibles" son de la pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-28 · Listar profesores con su grupo")
class US28ListarProfesoresTest {

    private static final String URL = "/api/teachers";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (profesores, grupos, asignaciones, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "disciplines, billing_periods RESTART IDENTITY CASCADE");
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
    }

    // ------------------------------------------------------------------
    //  Listado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado por defecto: solo los profesores activos")
    void listadoPorDefecto() {
        createTeacher("Lucía", "Ferrer", null, true);
        createTeacher("Sergio", "Nieto", null, false);

        HttpResponse<String> response = staff.get(URL);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(lastNames(response.body())).containsExactly("Ferrer");
    }

    @Test
    @DisplayName("Datos de cada profesor: id, nombre, apellido, teléfono, estado y grupos con su disciplina")
    void datosDeCadaProfesor() {
        long voley = createDiscipline("Vóley", true, "tabler:ball-volleyball", "#7E22CE");
        long group = createGroup(voley, "Sub-14 femenino", true);
        createPerson("Otra", "Persona"); // corre los ids de personas para que no coincidan con los de profesores
        long ferrer = createTeacher("Lucía", "Ferrer", "351 15 277-0934", true);
        createTeacher("Sofía", "Mordini", null, true);
        assign(group, ferrer, "HEAD");

        String body = staff.get(URL).body();

        Map<String, Object> t = teacher(body, "Ferrer");
        assertThat(((Number) t.get("id")).longValue()).isEqualTo(ferrer);
        assertThat(t.get("firstName")).isEqualTo("Lucía");
        assertThat(t.get("lastName")).isEqualTo("Ferrer");
        assertThat(t.get("phone")).isEqualTo("351 15 277-0934");
        assertThat(t.get("isActive")).isEqualTo(true);
        List<Map<String, Object>> groups = groups(t);
        assertThat(groups).hasSize(1);
        Map<String, Object> g = groups.get(0);
        assertThat(((Number) g.get("id")).longValue()).isEqualTo(group);
        assertThat(g.get("name")).isEqualTo("Sub-14 femenino");
        Map<String, Object> discipline = (Map<String, Object>) g.get("discipline");
        assertThat(((Number) discipline.get("id")).longValue()).isEqualTo(voley);
        assertThat(discipline.get("name")).isEqualTo("Vóley");
        assertThat(discipline.get("icon")).isEqualTo("tabler:ball-volleyball");
        assertThat((String) discipline.get("colorHex")).isEqualToIgnoringCase("#7E22CE");

        assertThat(teacher(body, "Mordini").get("phone")).isNull();
    }

    @Test
    @DisplayName("El rol en cada grupo: HEAD para titular y ASSISTANT para ayudante")
    void rolEnCadaGrupo() {
        long voley = createDiscipline("Vóley", true);
        long sub14 = createGroup(voley, "Sub-14", true);
        long mayores = createGroup(voley, "Mayores", true);
        long costa = createTeacher("Hernán", "Costa", null, true);
        assign(sub14, costa, "ASSISTANT");
        assign(mayores, costa, "HEAD");

        Map<String, Object> t = teacher(staff.get(URL).body(), "Costa");

        assertThat(group(t, "Sub-14").get("role")).isEqualTo("ASSISTANT");
        assertThat(group(t, "Mayores").get("role")).isEqualTo("HEAD");
    }

    @Test
    @DisplayName("Orden de los grupos: primero titular y después ayudante, y en cada rol por disciplina y nombre")
    void ordenDeLosGrupos() {
        long voley = createDiscipline("Vóley", true);
        long natacion = createDiscipline("Natación", true);
        long ajedrez = createDiscipline("Ajedrez", true);
        long teacher = createTeacher("Mariano", "Villalba", null, true);
        assign(createGroup(voley, "Sub-16", true), teacher, "ASSISTANT");
        assign(createGroup(natacion, "Pre-competitivo", true), teacher, "HEAD");
        assign(createGroup(voley, "Mayores", true), teacher, "HEAD");
        assign(createGroup(natacion, "Escuelita", true), teacher, "ASSISTANT");
        assign(createGroup(ajedrez, "Taller", true), teacher, "ASSISTANT");
        assign(createGroup(natacion, "Adultos", true), teacher, "HEAD");

        Map<String, Object> t = teacher(staff.get(URL).body(), "Villalba");

        assertThat(groupNames(t)).containsExactly(
                "Adultos", "Pre-competitivo", "Mayores", "Taller", "Escuelita", "Sub-16");
    }

    @Test
    @DisplayName("Orden: los profesores por apellido y, a igual apellido, por nombre")
    void orden() {
        createTeacher("Vanina", "Ruiz", null, true);
        createTeacher("Lucía", "Ferrer", null, true);
        createTeacher("Mariano", "Villalba", null, true);
        createTeacher("Ana", "Ruiz", null, true);
        createTeacher("Hernán", "Costa", null, true);

        String body = staff.get(URL).body();

        assertThat(lastNames(body)).containsExactly("Costa", "Ferrer", "Ruiz", "Ruiz", "Villalba");
        assertThat((List<String>) JsonPath.read(body, "$[*].firstName"))
                .containsExactly("Hernán", "Lucía", "Ana", "Vanina", "Mariano");
    }

    @Test
    @DisplayName("Profesor sin grupos: aparece igual, con la lista de grupos vacía")
    void profesorSinGrupos() {
        createTeacher("Sofía", "Mordini", null, true);

        Map<String, Object> t = teacher(staff.get(URL).body(), "Mordini");

        assertThat(groups(t)).isEmpty();
    }

    @Test
    @DisplayName("Solo grupos vigentes: no figuran los grupos desactivados ni los de disciplinas desactivadas")
    void soloGruposVigentes() {
        long voley = createDiscipline("Vóley", true);
        long tenis = createDiscipline("Tenis", false);
        long avalos = createTeacher("Diego", "Ávalos", null, true);
        long ruiz = createTeacher("Vanina", "Ruiz", null, true);
        assign(createGroup(voley, "Mayores mixto", true), avalos, "HEAD");
        assign(createGroup(voley, "Sub-12", false), avalos, "ASSISTANT");
        assign(createGroup(tenis, "Iniciación tenis", true), avalos, "ASSISTANT");
        assign(createGroup(tenis, "Adultos tenis", true), ruiz, "HEAD");

        String body = staff.get(URL).body();

        assertThat(groupNames(teacher(body, "Ávalos"))).containsExactly("Mayores mixto");
        // Su único grupo no es vigente: el profesor sigue apareciendo, sin grupos.
        assertThat(groups(teacher(body, "Ruiz"))).isEmpty();
    }

    @Test
    @DisplayName("Ver los inactivos: suma los profesores inactivos, marcados, con sus grupos vigentes")
    void verLosInactivos() {
        long voley = createDiscipline("Vóley", true);
        createTeacher("Lucía", "Ferrer", null, true);
        long nieto = createTeacher("Sergio", "Nieto", null, false);
        assign(createGroup(voley, "Sub-14", true), nieto, "ASSISTANT");

        String body = staff.get(URL + "?includeInactive=true").body();

        assertThat(lastNames(body)).containsExactly("Ferrer", "Nieto");
        assertThat(teacher(body, "Ferrer").get("isActive")).isEqualTo(true);
        Map<String, Object> n = teacher(body, "Nieto");
        assertThat(n.get("isActive")).isEqualTo(false);
        assertThat(groupNames(n)).containsExactly("Sub-14");
    }

    @Test
    @DisplayName("Buscar por nombre: parte del nombre o del apellido, sin importar mayúsculas")
    void buscarPorNombre() {
        createTeacher("Vanina", "Ruiz", null, true);
        createTeacher("Lucía", "Ferrer", null, true);
        createTeacher("Mariano", "Villalba", null, true);
        createTeacher("Luciano", "Costa", null, true);

        assertThat(lastNames(staff.get(URL + "?search=RUI").body())).containsExactly("Ruiz");
        assertThat(lastNames(staff.get(URL + "?search=luc").body())).containsExactly("Costa", "Ferrer");
    }

    @Test
    @DisplayName("Filtrar por disciplina: solo quienes tienen un grupo activo de ella, y cada uno trae todos sus grupos")
    void filtrarPorDisciplina() {
        long voley = createDiscipline("Vóley", true);
        long natacion = createDiscipline("Natación", true);
        long villalba = createTeacher("Mariano", "Villalba", null, true);
        long ruiz = createTeacher("Vanina", "Ruiz", null, true);
        long costa = createTeacher("Hernán", "Costa", null, true);
        createTeacher("Sofía", "Mordini", null, true);
        assign(createGroup(voley, "Sub-14 masculino", true), villalba, "HEAD");
        assign(createGroup(natacion, "Pre-competitivo", true), villalba, "ASSISTANT");
        assign(createGroup(natacion, "Escuelita inicial", true), ruiz, "HEAD");
        assign(createGroup(voley, "Sub-12", false), costa, "HEAD"); // grupo desactivado: no cuenta

        String body = staff.get(URL + "?disciplineId=" + voley).body();

        assertThat(lastNames(body)).containsExactly("Villalba");
        assertThat(groupNames(teacher(body, "Villalba"))).containsExactly("Sub-14 masculino", "Pre-competitivo");
    }

    @Test
    @DisplayName("Filtrar por disciplina: una disciplina inactiva o que no existe devuelve la lista vacía")
    void filtrarPorDisciplinaInactivaOInexistente() {
        long tenis = createDiscipline("Tenis", false);
        long teacher = createTeacher("Diego", "Ávalos", null, true);
        assign(createGroup(tenis, "Iniciación tenis", true), teacher, "ASSISTANT");

        HttpResponse<String> inactive = staff.get(URL + "?disciplineId=" + tenis);
        HttpResponse<String> missing = staff.get(URL + "?disciplineId=9999");

        assertThat(inactive.statusCode()).isEqualTo(200);
        assertThat(lastNames(inactive.body())).isEmpty();
        assertThat(missing.statusCode()).isEqualTo(200);
        assertThat(lastNames(missing.body())).isEmpty();
    }

    @Test
    @DisplayName("Combinar filtros: búsqueda, disciplina e inactivos a la vez")
    void combinarFiltros() {
        long voley = createDiscipline("Vóley", true);
        long natacion = createDiscipline("Natación", true);
        long ferrer = createTeacher("Lucía", "Ferrer", null, true);
        long costa = createTeacher("Luciano", "Costa", null, false);
        long ruiz = createTeacher("Vanina", "Ruiz", null, true);
        assign(createGroup(voley, "Sub-14 femenino", true), ferrer, "HEAD");
        assign(createGroup(voley, "Mayores mixto", true), costa, "HEAD");
        assign(createGroup(natacion, "Escuelita", true), ruiz, "HEAD");

        String activos = staff.get(URL + "?search=luc&disciplineId=" + voley).body();
        String todos = staff.get(URL + "?search=luc&disciplineId=" + voley + "&includeInactive=true").body();

        assertThat(lastNames(activos)).containsExactly("Ferrer");
        assertThat(lastNames(todos)).containsExactly("Costa", "Ferrer");
    }

    @Test
    @DisplayName("Sin resultados: responde 200 con la lista vacía")
    void sinResultados() {
        createTeacher("Lucía", "Ferrer", null, true);

        HttpResponse<String> response = staff.get(URL + "?search=zzz");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(lastNames(response.body())).isEmpty();
    }

    @Test
    @DisplayName("Sin profesores cargados: responde 200 con la lista vacía, también pidiendo los inactivos")
    void sinProfesoresCargados() {
        HttpResponse<String> response = staff.get(URL);
        HttpResponse<String> withInactive = staff.get(URL + "?includeInactive=true");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(lastNames(response.body())).isEmpty();
        assertThat(withInactive.statusCode()).isEqualTo(200);
        assertThat(lastNames(withInactive.body())).isEmpty();
    }

    @Test
    @DisplayName("Fuente única: un cambio en las asignaciones se ve en el listado sin hacer nada aparte")
    void fuenteUnica() {
        long voley = createDiscipline("Vóley", true);
        long sub14 = createGroup(voley, "Sub-14", true);
        long mayores = createGroup(voley, "Mayores", true);
        long teacher = createTeacher("Hernán", "Costa", null, true);
        assign(sub14, teacher, "HEAD");
        assertThat(groupNames(teacher(staff.get(URL).body(), "Costa"))).containsExactly("Sub-14");

        jdbc.update("DELETE FROM group_teachers WHERE discipline_group_id = ?", sub14);
        assign(mayores, teacher, "ASSISTANT");

        Map<String, Object> t = teacher(staff.get(URL).body(), "Costa");
        assertThat(groupNames(t)).containsExactly("Mayores");
        assertThat(group(t, "Mayores").get("role")).isEqualTo("ASSISTANT");
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Permisos: el contador no puede ver el listado, el administrador sí")
    void soloSecretariaYAdministrador() {
        createTeacher("Lucía", "Ferrer", null, true);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").get(URL), 403, "FORBIDDEN");
        HttpResponse<String> admin = loggedIn("admin@gmail.com").get(URL);
        assertThat(admin.statusCode()).isEqualTo(200);
        assertThat(lastNames(admin.body())).containsExactly("Ferrer");
    }

    @Test
    @DisplayName("Sin sesión: el listado responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Filtro inválido: una disciplina que no es un número responde 400 VALIDATION_ERROR")
    void filtroInvalido() {
        HttpResponse<String> response = staff.get(URL + "?disciplineId=voley");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("disciplineId");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private List<String> lastNames(String body) {
        return JsonPath.read(body, "$[*].lastName");
    }

    private Map<String, Object> teacher(String body, String lastName) {
        List<Map<String, Object>> found = JsonPath.read(body, "$[?(@.lastName == '" + lastName + "')]");
        assertThat(found).as("el profesor «%s» en el listado", lastName).hasSize(1);
        return found.get(0);
    }

    private List<Map<String, Object>> groups(Map<String, Object> teacher) {
        return (List<Map<String, Object>>) teacher.get("groups");
    }

    private List<String> groupNames(Map<String, Object> teacher) {
        return groups(teacher).stream().map(g -> (String) g.get("name")).toList();
    }

    private Map<String, Object> group(Map<String, Object> teacher, String name) {
        List<Map<String, Object>> found = groups(teacher).stream().filter(g -> name.equals(g.get("name"))).toList();
        assertThat(found).as("el grupo «%s» del profesor", name).hasSize(1);
        return found.get(0);
    }

    private long createDiscipline(String name, boolean active) {
        return createDiscipline(name, active, "tabler:swimming", "#1D4ED8");
    }

    private long createDiscipline(String name, boolean active, String icon, String colorHex) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, name, icon, colorHex, active);
    }

    private long createGroup(long disciplineId, String name, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, is_active) VALUES (?, ?, ?) RETURNING id",
                Long.class, disciplineId, name, active);
    }

    private long createPerson(String firstName, String lastName) {
        return jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES (?, ?) RETURNING id",
                Long.class, firstName, lastName);
    }

    /** Crea la persona y la registra como profesor. Devuelve el id del profesor. */
    private long createTeacher(String firstName, String lastName, String phone, boolean active) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, phone) VALUES (?, ?, ?) RETURNING id",
                Long.class, firstName, lastName, phone);
        return jdbc.queryForObject("INSERT INTO teachers (person_id, is_active) VALUES (?, ?) RETURNING id",
                Long.class, person, active);
    }

    private void assign(long groupId, long teacherId, String role) {
        jdbc.update("INSERT INTO group_teachers (discipline_group_id, teacher_id, role) "
                + "VALUES (?, ?, CAST(? AS teacher_role))", groupId, teacherId, role);
    }
}
