package ar.org.centroblancoynegro.gestion.evaluacion.us25;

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
 * Tests ocultos de la US-25 · Administrar profesores.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Después del alta" y los avisos de la
 * pantalla van en la lista de verificación del frontend.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-25 · Administrar profesores")
class US25AdministrarProfesoresTest {

    private static final String PATH = "/api/teachers";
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
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (profesores, socios, responsables, grupos, asignaciones, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, third_parties, "
                + "disciplines RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        category = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES ('Activo', true) RETURNING id", Long.class);
        nextMemberNumber = 2500;
    }

    // ------------------------------------------------------------------
    //  Alta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Alta sobre una persona que ya existe: queda registrada como profesor, activa, sin crear otra persona")
    void altaSobrePersonaExistente() {
        long person = createPerson("Silvina Andrea", "Garay", "29105882");
        long peopleBefore = countPeople();

        HttpResponse<String> response = staff.post(PATH,
                createWithPerson(person, LocalDate.of(2022, 3, 1), "Dicta los sábados."));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith(PATH + "/" + id));
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();
        assertThat(((Number) JsonPath.read(response.body(), "$.person.id")).longValue()).isEqualTo(person);
        assertThat((String) JsonPath.read(response.body(), "$.hiredOn")).isEqualTo("2022-03-01");
        assertThat((String) JsonPath.read(response.body(), "$.notes")).isEqualTo("Dicta los sábados.");

        Map<String, Object> row = teacherRow(id);
        assertThat(((Number) row.get("person_id")).longValue()).isEqualTo(person);
        assertThat(row.get("is_active")).isEqualTo(true);
        assertThat(countPeople()).isEqualTo(peopleBefore);
    }

    @Test
    @DisplayName("Alta de una persona nueva: crea la persona y el profesor en una sola operación")
    void altaDePersonaNueva() {
        long peopleBefore = countPeople();

        HttpResponse<String> response = staff.post(PATH, createWithNewPerson(
                "Martín Ezequiel", "García", "22418307", LocalDate.of(1972, 4, 9),
                "martin.garcia@correo.com.ar", "351 15 402-1180", "San Martín 120", null, null));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        long person = ((Number) JsonPath.read(response.body(), "$.person.id")).longValue();
        assertThat(countPeople()).isEqualTo(peopleBefore + 1);
        assertThat(((Number) teacherRow(id).get("person_id")).longValue()).isEqualTo(person);
        Map<String, Object> p = personRow(person);
        assertThat(p.get("first_name")).isEqualTo("Martín Ezequiel");
        assertThat(p.get("last_name")).isEqualTo("García");
        assertThat(p.get("document_number")).isEqualTo("22418307");
        assertThat(p.get("birth_date").toString()).isEqualTo("1972-04-09");
        assertThat(p.get("email")).isEqualTo("martin.garcia@correo.com.ar");
        assertThat(p.get("phone")).isEqualTo("351 15 402-1180");
        assertThat(p.get("address")).isEqualTo("San Martín 120");
    }

    @Test
    @DisplayName("Alta de una persona nueva: sin documento ni fecha de nacimiento se rechaza y no se crea nada")
    void altaDePersonaNuevaIncompleta() {
        long peopleBefore = countPeople();

        HttpResponse<String> response = staff.post(PATH, createWithNewPerson(
                "Martín", "García", null, null, null, null, null, null, null));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields"))
                .contains("person.documentNumber", "person.birthDate");
        assertThat(countPeople()).isEqualTo(peopleBefore);
        assertThat(countTeachers()).isZero();
    }

    @Test
    @DisplayName("La búsqueda va contra todas las personas: encuentra socios y responsables, y se los puede registrar")
    void busquedaContraTodasLasPersonas() {
        long socio = createPerson("Ramiro", "Quiroga", "30111222");
        createMember(socio, "ACTIVE");
        long hijo = createPerson("Tomás", "Quiroga Paz", "50111333");
        long responsable = createPerson("Laura", "Paz", "28111444");
        addGuardian(createMember(hijo, "ACTIVE"), responsable);

        String body = staff.get("/api/people/search?q=paz").body();

        Map<String, Object> found = findPerson(body, responsable);
        assertThat(found.get("isGuardian")).isEqualTo(true);
        assertThat(found.get("isTeacher")).isEqualTo(false);
        assertThat(findPerson(body, hijo).get("isGuardian")).isEqualTo(false);
        assertThat(findPerson(staff.get("/api/people/search?q=quiroga").body(), socio).get("isGuardian"))
                .isEqualTo(false);

        assertThat(staff.post(PATH, createWithPerson(responsable, null, null)).statusCode()).isEqualTo(201);
        assertThat(staff.post(PATH, createWithPerson(socio, null, null)).statusCode()).isEqualTo(201);
        assertThat((Boolean) findPerson(staff.get("/api/people/search?q=paz").body(), responsable)
                .get("isTeacher")).isTrue();
    }

    @Test
    @DisplayName("Ya es profesor: se rechaza aunque esté inactivo, e informa cuál es el profesor")
    void yaEsProfesor() {
        long person = createPerson("Pablo Daniel", "Gargiulo", "25770413");
        long teacher = createTeacher(person, false, null, null);

        HttpResponse<String> response = staff.post(PATH, createWithPerson(person, null, null));

        Errors.verify(response, 409, "PERSON_ALREADY_TEACHER");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.teacher.id")).longValue()).isEqualTo(teacher);
        assertThat((Boolean) JsonPath.read(response.body(), "$.details.teacher.isActive")).isFalse();
        assertThat(countTeachers()).isEqualTo(1);
    }

    @Test
    @DisplayName("Fecha de ingreso opcional: sin fecha el profesor se crea igual")
    void fechaDeIngresoOpcional() {
        long person = createPerson("Silvina", "Garay", "29105882");

        HttpResponse<String> response = staff.post(PATH, createWithPerson(person, null, null));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat((Object) JsonPath.read(response.body(), "$.hiredOn")).isNull();
        assertThat(teacherRow(id).get("hired_on")).isNull();
    }

    @Test
    @DisplayName("Fecha de ingreso futura: mañana se rechaza al dar de alta; hoy se acepta")
    void fechaDeIngresoFuturaAlDarDeAlta() {
        long person = createPerson("Silvina", "Garay", "29105882");
        long other = createPerson("Hernán", "Costa", "27631999");

        Errors.verify(staff.post(PATH, createWithPerson(person, today.plusDays(1), null)), 400, "FUTURE_HIRE_DATE");
        assertThat(countTeachers()).isZero();

        assertThat(staff.post(PATH, createWithPerson(other, today, null)).statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("Fecha de ingreso futura: también se rechaza al editar, y el profesor queda como estaba")
    void fechaDeIngresoFuturaAlEditar() {
        long person = createPerson("Silvina", "Garay", "29105882");
        long teacher = createTeacher(person, true, LocalDate.of(2020, 1, 10), null);

        HttpResponse<String> response = staff.put(PATH + "/" + teacher,
                editRequest("Silvina", "Garay", "29105882", LocalDate.of(1980, 1, 1), today.plusDays(1), null));

        Errors.verify(response, 400, "FUTURE_HIRE_DATE");
        assertThat(teacherRow(teacher).get("hired_on").toString()).isEqualTo("2020-01-10");
    }

    // ------------------------------------------------------------------
    //  Edición
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Editar los datos del profesor: cambian la fecha de ingreso y las observaciones")
    void editarDatosDelProfesor() {
        long person = createPerson("Silvina", "Garay", "29105882");
        long teacher = createTeacher(person, true, LocalDate.of(2020, 1, 10), "Antes");

        HttpResponse<String> response = staff.put(PATH + "/" + teacher,
                editRequest("Silvina", "Garay", "29105882", LocalDate.of(1980, 1, 1), LocalDate.of(2019, 6, 3),
                        "Ahora dicta también los martes."));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.hiredOn")).isEqualTo("2019-06-03");
        assertThat((String) JsonPath.read(response.body(), "$.notes")).isEqualTo("Ahora dicta también los martes.");
        Map<String, Object> row = teacherRow(teacher);
        assertThat(row.get("hired_on").toString()).isEqualTo("2019-06-03");
        assertThat(row.get("notes")).isEqualTo("Ahora dicta también los martes.");
    }

    @Test
    @DisplayName("Editar los datos personales: nombre, documento y contacto se corrigen en la misma persona, que ve todo rol")
    void editarDatosPersonales() {
        long person = createPerson("Silvina", "Garai", "29105882");
        long member = createMember(person, "ACTIVE");
        long teacher = createTeacher(person, true, null, null);
        long peopleBefore = countPeople();

        HttpResponse<String> response = staff.put(PATH + "/" + teacher, """
                { "person": { "firstName": "Silvina Andrea", "lastName": "Garay", "documentType": "DNI",
                              "documentNumber": "29105883", "birthDate": "1981-02-17",
                              "email": "silvina.garay@correo.com.ar", "phone": "351 15 300-4455",
                              "address": "Ituzaingó 540" },
                  "hiredOn": null, "notes": null }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.person.id")).longValue()).isEqualTo(person);
        assertThat(countPeople()).isEqualTo(peopleBefore);
        Map<String, Object> p = personRow(person);
        assertThat(p.get("first_name")).isEqualTo("Silvina Andrea");
        assertThat(p.get("last_name")).isEqualTo("Garay");
        assertThat(p.get("document_number")).isEqualTo("29105883");
        assertThat(p.get("birth_date").toString()).isEqualTo("1981-02-17");
        assertThat(p.get("email")).isEqualTo("silvina.garay@correo.com.ar");
        assertThat(p.get("phone")).isEqualTo("351 15 300-4455");
        assertThat(p.get("address")).isEqualTo("Ituzaingó 540");
        // El socio es la misma persona: ve el cambio sin tocar nada más.
        String memberBody = staff.get("/api/members/" + member).body();
        assertThat((String) JsonPath.read(memberBody, "$.person.lastName")).isEqualTo("Garay");
        assertThat((String) JsonPath.read(memberBody, "$.person.phone")).isEqualTo("351 15 300-4455");
    }

    @Test
    @DisplayName("Editar los datos personales: la ficha informa los otros roles vigentes de la persona, para el aviso")
    void otrosRoles() {
        long conRoles = createPerson("Laura", "Paz", "28111444");
        createMember(conRoles, "ACTIVE");
        addGuardian(createMember(createPerson("Tomás", "Paz", "50111333"), "ACTIVE"), conRoles);
        createThirdParty("Paz Laura", conRoles, true);
        long teacherConRoles = createTeacher(conRoles, true, null, null);

        long soloProfesor = createTeacher(createPerson("Sofía", "Mordini", "33111555"), true, null, null);

        long conRolesNoVigentes = createPerson("Hernán", "Costa", "27631999");
        createMember(conRolesNoVigentes, "INACTIVE"); // dado de baja: no es un rol vigente
        createThirdParty("Costa Hernán", conRolesNoVigentes, false); // tercero desactivado: tampoco
        long teacherNoVigentes = createTeacher(conRolesNoVigentes, true, null, null);

        assertThat((List<String>) JsonPath.read(staff.get(PATH + "/" + teacherConRoles).body(), "$.otherRoles"))
                .containsExactlyInAnyOrder("MEMBER", "GUARDIAN", "THIRD_PARTY");
        assertThat((List<String>) JsonPath.read(staff.get(PATH + "/" + soloProfesor).body(), "$.otherRoles"))
                .isEmpty();
        assertThat((List<String>) JsonPath.read(staff.get(PATH + "/" + teacherNoVigentes).body(), "$.otherRoles"))
                .isEmpty();
    }

    // ------------------------------------------------------------------
    //  Documento repetido
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Documento repetido al crear: se rechaza, informa quién lo tiene y no crea nada")
    void documentoRepetidoAlCrear() {
        long holder = createPerson("Claudia Beatriz", "Pereyra", "27631044");
        long peopleBefore = countPeople();

        HttpResponse<String> response = staff.post(PATH, createWithNewPerson(
                "Claudia", "Pereira", "27631044", LocalDate.of(1979, 8, 2), null, null, null, null, null));

        Errors.verify(response, 409, "DUPLICATE_DOCUMENT");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields"))
                .containsExactly("person.documentNumber");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.person.id")).longValue()).isEqualTo(holder);
        assertThat((String) JsonPath.read(response.body(), "$.details.person.lastName")).isEqualTo("Pereyra");
        assertThat((String) JsonPath.read(response.body(), "$.details.person.firstName")).isEqualTo("Claudia Beatriz");
        assertThat(countPeople()).isEqualTo(peopleBefore);
        assertThat(countTeachers()).isZero();
    }

    @Test
    @DisplayName("Documento repetido al editar: se rechaza con el de otra persona; con el suyo propio se guarda")
    void documentoRepetidoAlEditar() {
        long holder = createPerson("Claudia Beatriz", "Pereyra", "27631044");
        long person = createPerson("Silvina", "Garay", "29105882");
        long teacher = createTeacher(person, true, null, null);

        HttpResponse<String> repeated = staff.put(PATH + "/" + teacher,
                editRequest("Silvina", "Garay", "27631044", LocalDate.of(1980, 1, 1), null, null));

        Errors.verify(repeated, 409, "DUPLICATE_DOCUMENT");
        assertThat(((Number) JsonPath.read(repeated.body(), "$.details.person.id")).longValue()).isEqualTo(holder);
        assertThat(personRow(person).get("document_number")).isEqualTo("29105882");

        HttpResponse<String> own = staff.put(PATH + "/" + teacher,
                editRequest("Silvina Andrea", "Garay", "29105882", LocalDate.of(1980, 1, 1), null, null));
        assertThat(own.statusCode()).isEqualTo(200);
        assertThat(personRow(person).get("first_name")).isEqualTo("Silvina Andrea");
    }

    // ------------------------------------------------------------------
    //  Desactivar y reactivar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Desactivación válida: un profesor sin grupos queda inactivo")
    void desactivacionValida() {
        long teacher = createTeacher(createPerson("Sofía", "Mordini", "33111555"), true, null, null);

        HttpResponse<String> response = staff.post(PATH + "/" + teacher + "/deactivate", "");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isFalse();
        assertThat(teacherRow(teacher).get("is_active")).isEqualTo(false);
    }

    @Test
    @DisplayName("Bloqueo con grupos activos: se rechaza e informa solo los grupos activos, con disciplina y rol")
    void bloqueoConGruposActivos() {
        long voley = createDiscipline("Vóley", true);
        long natacion = createDiscipline("Natación", true);
        long teacher = createTeacher(createPerson("Mariano", "Villalba", "31442087"), true, null, null);
        long sub14 = createGroup(voley, "Sub-14 masculino", true);
        long pre = createGroup(natacion, "Pre-competitivo", true);
        assign(sub14, teacher, "HEAD");
        assign(pre, teacher, "ASSISTANT");
        assign(createGroup(voley, "Sub-12", false), teacher, "ASSISTANT"); // grupo inactivo: no bloquea

        HttpResponse<String> response = staff.post(PATH + "/" + teacher + "/deactivate", "");

        Errors.verify(response, 409, "TEACHER_HAS_ACTIVE_GROUPS");
        List<Map<String, Object>> groups = JsonPath.read(response.body(), "$.details.groups");
        assertThat(groups).extracting(g -> g.get("name"))
                .containsExactlyInAnyOrder("Sub-14 masculino", "Pre-competitivo");
        Map<String, Object> g = groups.stream().filter(x -> "Sub-14 masculino".equals(x.get("name"))).findFirst()
                .orElseThrow();
        assertThat(((Number) g.get("id")).longValue()).isEqualTo(sub14);
        assertThat(g.get("role")).isEqualTo("HEAD");
        assertThat(((Map<String, Object>) g.get("discipline")).get("name")).isEqualTo("Vóley");
        assertThat(((Number) ((Map<String, Object>) g.get("discipline")).get("id")).longValue()).isEqualTo(voley);
        Map<String, Object> a = groups.stream().filter(x -> "Pre-competitivo".equals(x.get("name"))).findFirst()
                .orElseThrow();
        assertThat(a.get("role")).isEqualTo("ASSISTANT");
        assertThat(teacherRow(teacher).get("is_active")).isEqualTo(true);
    }

    @Test
    @DisplayName("Bloqueo con grupos activos: un grupo activo de una disciplina desactivada no bloquea")
    void grupoDeDisciplinaDesactivadaNoBloquea() {
        long tenis = createDiscipline("Tenis", false);
        long teacher = createTeacher(createPerson("Vanina", "Ruiz", "32111666"), true, null, null);
        assign(createGroup(tenis, "Iniciación tenis", true), teacher, "HEAD");

        HttpResponse<String> response = staff.post(PATH + "/" + teacher + "/deactivate", "");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(teacherRow(teacher).get("is_active")).isEqualTo(false);
    }

    @Test
    @DisplayName("Sin cascada: al desactivar, las asignaciones a grupos inactivos se conservan")
    void sinCascada() {
        long voley = createDiscipline("Vóley", true);
        long tenis = createDiscipline("Tenis", false);
        long teacher = createTeacher(createPerson("Diego", "Acosta", "30999111"), true, null, null);
        long sub12 = createGroup(voley, "Sub-12", false);
        long iniciacion = createGroup(tenis, "Iniciación tenis", true);
        assign(sub12, teacher, "ASSISTANT");
        assign(iniciacion, teacher, "HEAD");

        assertThat(staff.post(PATH + "/" + teacher + "/deactivate", "").statusCode()).isEqualTo(200);

        assertThat(assignments(teacher)).containsExactlyInAnyOrder(
                Map.of("discipline_group_id", (int) sub12, "role", "ASSISTANT"),
                Map.of("discipline_group_id", (int) iniciacion, "role", "HEAD"));
    }

    @Test
    @DisplayName("La fila se conserva: al desactivar no se borra y conserva sus datos")
    void laFilaSeConserva() {
        long person = createPerson("Sergio Daniel", "Nieto", "27118540");
        long teacher = createTeacher(person, true, LocalDate.of(2018, 3, 15), "Guardavidas.");

        assertThat(staff.post(PATH + "/" + teacher + "/deactivate", "").statusCode()).isEqualTo(200);

        Map<String, Object> row = teacherRow(teacher);
        assertThat(((Number) row.get("person_id")).longValue()).isEqualTo(person);
        assertThat(row.get("hired_on").toString()).isEqualTo("2018-03-15");
        assertThat(row.get("notes")).isEqualTo("Guardavidas.");
        assertThat(personRow(person).get("last_name")).isEqualTo("Nieto");
        HttpResponse<String> profile = staff.get(PATH + "/" + teacher);
        assertThat(profile.statusCode()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(profile.body(), "$.isActive")).isFalse();
    }

    @Test
    @DisplayName("La persona no se toca: al desactivarlo como profesor sigue siendo socio y responsable")
    void laPersonaNoSeToca() {
        long person = createPerson("Laura", "Paz", "28111444");
        long member = createMember(person, "ACTIVE");
        long child = createMember(createPerson("Tomás", "Paz", "50111333"), "ACTIVE");
        addGuardian(child, person);
        long teacher = createTeacher(person, true, null, null);

        assertThat(staff.post(PATH + "/" + teacher + "/deactivate", "").statusCode()).isEqualTo(200);

        assertThat(jdbc.queryForObject("SELECT status::text FROM members WHERE id = ?", String.class, member))
                .isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM member_guardians WHERE member_id = ? AND guardian_person_id = ?",
                Long.class, child, person)).isEqualTo(1);
        assertThat(personRow(person).get("first_name")).isEqualTo("Laura");
    }

    @Test
    @DisplayName("Reactivación: vuelve a estar activo y sus asignaciones siguen como estaban")
    void reactivacion() {
        long voley = createDiscipline("Vóley", true);
        long teacher = createTeacher(createPerson("Sergio Daniel", "Nieto", "27118540"), false, null, null);
        long sub12 = createGroup(voley, "Sub-12", false);
        assign(sub12, teacher, "ASSISTANT");

        HttpResponse<String> response = staff.post(PATH + "/" + teacher + "/reactivate", "");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();
        assertThat(teacherRow(teacher).get("is_active")).isEqualTo(true);
        assertThat(assignments(teacher)).containsExactly(Map.of("discipline_group_id", (int) sub12, "role", "ASSISTANT"));
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede dar de alta, editar, desactivar ni reactivar")
    void soloSecretariaYAdministrador() {
        long person = createPerson("Silvina", "Garay", "29105882");
        long active = createTeacher(createPerson("Sofía", "Mordini", "33111555"), true, null, null);
        long inactive = createTeacher(createPerson("Sergio", "Nieto", "27118540"), false, null, null);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client accountant = loggedIn("contador@gmail.com");

        Errors.verify(accountant.post(PATH, createWithPerson(person, null, null)), 403, "FORBIDDEN");
        Errors.verify(accountant.put(PATH + "/" + active,
                editRequest("Sofía", "Mordini", "33111555", LocalDate.of(1990, 1, 1), null, "x")), 403, "FORBIDDEN");
        Errors.verify(accountant.post(PATH + "/" + active + "/deactivate", ""), 403, "FORBIDDEN");
        Errors.verify(accountant.post(PATH + "/" + inactive + "/reactivate", ""), 403, "FORBIDDEN");
        assertThat(countTeachers()).isEqualTo(2);
        assertThat(teacherRow(active).get("is_active")).isEqualTo(true);
        assertThat(teacherRow(inactive).get("is_active")).isEqualTo(false);

        assertThat(loggedIn("admin@gmail.com").post(PATH, createWithPerson(person, null, null)).statusCode())
                .isEqualTo(201);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Persona en el alta: personId y person juntos, ninguno o un personId inexistente responden VALIDATION_ERROR")
    void personaEnElAlta() {
        long person = createPerson("Silvina", "Garay", "29105882");

        Errors.verify(staff.post(PATH, """
                { "personId": %d,
                  "person": { "firstName": "Otra", "lastName": "Persona", "documentType": "DNI",
                              "documentNumber": "40111222", "birthDate": "1990-01-01",
                              "email": null, "phone": null, "address": null },
                  "hiredOn": null, "notes": null }
                """.formatted(person)), 400, "VALIDATION_ERROR");
        Errors.verify(staff.post(PATH, """
                { "personId": null, "person": null, "hiredOn": null, "notes": null }
                """), 400, "VALIDATION_ERROR");
        HttpResponse<String> missing = staff.post(PATH, createWithPerson(9999, null, null));
        Errors.verify(missing, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(missing.body(), "$.details.fields")).contains("personId");
        assertThat(countTeachers()).isZero();
    }

    @Test
    @DisplayName("Desactivar o reactivar dos veces: responde 200 y lo deja en el mismo estado")
    void desactivarOReactivarDosVeces() {
        long inactive = createTeacher(createPerson("Sergio", "Nieto", "27118540"), false, null, null);
        long active = createTeacher(createPerson("Sofía", "Mordini", "33111555"), true, null, null);

        HttpResponse<String> deactivate = staff.post(PATH + "/" + inactive + "/deactivate", "");
        HttpResponse<String> reactivate = staff.post(PATH + "/" + active + "/reactivate", "");

        assertThat(deactivate.statusCode()).isEqualTo(200);
        assertThat(teacherRow(inactive).get("is_active")).isEqualTo(false);
        assertThat(reactivate.statusCode()).isEqualTo(200);
        assertThat(teacherRow(active).get("is_active")).isEqualTo(true);
    }

    @Test
    @DisplayName("Profesor inexistente: editar, desactivar y reactivar responden 404 TEACHER_NOT_FOUND")
    void profesorInexistente() {
        Errors.verify(staff.put(PATH + "/9999",
                editRequest("Sofía", "Mordini", "33111555", LocalDate.of(1990, 1, 1), null, null)),
                404, "TEACHER_NOT_FOUND");
        Errors.verify(staff.post(PATH + "/9999/deactivate", ""), 404, "TEACHER_NOT_FOUND");
        Errors.verify(staff.post(PATH + "/9999/reactivate", ""), 404, "TEACHER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: el alta responde 401 UNAUTHENTICATED")
    void sinSesion() {
        long person = createPerson("Silvina", "Garay", "29105882");

        Errors.verify(new Client(port).post(PATH, createWithPerson(person, null, null)), 401, "UNAUTHENTICATED");
        assertThat(countTeachers()).isZero();
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String json(Object value) {
        if (value == null) {
            return "null";
        }
        return value instanceof String || value instanceof LocalDate ? "\"" + value + "\"" : value.toString();
    }

    private static String createWithPerson(long personId, LocalDate hiredOn, String notes) {
        return """
                { "personId": %d, "person": null, "hiredOn": %s, "notes": %s }
                """.formatted(personId, json(hiredOn), json(notes));
    }

    private static String createWithNewPerson(String firstName, String lastName, String documentNumber,
            LocalDate birthDate, String email, String phone, String address, LocalDate hiredOn, String notes) {
        return """
                { "personId": null,
                  "person": { "firstName": %s, "lastName": %s, "documentType": "DNI", "documentNumber": %s,
                              "birthDate": %s, "email": %s, "phone": %s, "address": %s },
                  "hiredOn": %s, "notes": %s }
                """.formatted(json(firstName), json(lastName), json(documentNumber), json(birthDate), json(email),
                json(phone), json(address), json(hiredOn), json(notes));
    }

    private static String editRequest(String firstName, String lastName, String documentNumber, LocalDate birthDate,
            LocalDate hiredOn, String notes) {
        return """
                { "person": { "firstName": %s, "lastName": %s, "documentType": "DNI", "documentNumber": %s,
                              "birthDate": %s, "email": null, "phone": null, "address": null },
                  "hiredOn": %s, "notes": %s }
                """.formatted(json(firstName), json(lastName), json(documentNumber), json(birthDate), json(hiredOn),
                json(notes));
    }

    private Map<String, Object> findPerson(String body, long personId) {
        List<Map<String, Object>> found = JsonPath.read(body, "$[?(@.id == " + personId + ")]");
        assertThat(found).as("la persona %d en el buscador", personId).hasSize(1);
        return found.get(0);
    }

    private long countPeople() {
        return jdbc.queryForObject("SELECT count(*) FROM people", Long.class);
    }

    private long countTeachers() {
        return jdbc.queryForObject("SELECT count(*) FROM teachers", Long.class);
    }

    private Map<String, Object> teacherRow(long id) {
        return jdbc.queryForMap("SELECT * FROM teachers WHERE id = ?", id);
    }

    private Map<String, Object> personRow(long id) {
        return jdbc.queryForMap("SELECT * FROM people WHERE id = ?", id);
    }

    private List<Map<String, Object>> assignments(long teacherId) {
        return jdbc.queryForList("SELECT discipline_group_id, role::text AS role FROM group_teachers "
                + "WHERE teacher_id = ? ORDER BY discipline_group_id", teacherId);
    }

    private long createPerson(String firstName, String lastName, String documentNumber) {
        return jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, document_type, document_number, birth_date) "
                        + "VALUES (?, ?, 'DNI', ?, DATE '1980-01-01') RETURNING id",
                Long.class, firstName, lastName, documentNumber);
    }

    private long createTeacher(long personId, boolean active, LocalDate hiredOn, String notes) {
        return jdbc.queryForObject(
                "INSERT INTO teachers (person_id, is_active, hired_on, notes) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, personId, active, hiredOn == null ? null : Date.valueOf(hiredOn), notes);
    }

    private long createMember(long personId, String status) {
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on, left_on) "
                        + "VALUES (?, ?, ?, CAST(? AS member_status), DATE '2020-01-01', "
                        + "CASE WHEN ? = 'INACTIVE' THEN DATE '2025-06-30' END) RETURNING id",
                Long.class, personId, nextMemberNumber++, category, status, status);
    }

    private void addGuardian(long memberId, long guardianPersonId) {
        jdbc.update("INSERT INTO member_guardians (member_id, guardian_person_id, relationship) VALUES (?, ?, 'madre')",
                memberId, guardianPersonId);
    }

    private long createThirdParty(String legalName, long personId, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO third_parties (legal_name, person_id, is_active) VALUES (?, ?, ?) RETURNING id",
                Long.class, legalName, personId, active);
    }

    private long createDiscipline(String name, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) "
                        + "VALUES (?, 'tabler:swimming', '#1D4ED8', ?) RETURNING id",
                Long.class, name, active);
    }

    private long createGroup(long disciplineId, String name, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, is_active) VALUES (?, ?, ?) RETURNING id",
                Long.class, disciplineId, name, active);
    }

    private void assign(long groupId, long teacherId, String role) {
        jdbc.update("INSERT INTO group_teachers (discipline_group_id, teacher_id, role) "
                + "VALUES (?, ?, CAST(? AS teacher_role))", groupId, teacherId, role);
    }
}
