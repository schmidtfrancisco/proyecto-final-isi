package ar.org.centroblancoynegro.gestion.evaluacion.us9;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-9 · Administrar responsables de socio menor.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; las acciones de cada fila y los avisos de
 * la pantalla van en la lista de verificación del frontend.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-9 · Administrar responsables de socio menor")
class US9AdministrarResponsablesTest {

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

    int nextDocument;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (socios, responsables, profesores, cargos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, third_parties, "
                + "disciplines, billable_concepts, billing_periods RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        category = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES ('Cadete', true) RETURNING id", Long.class);
        nextMemberNumber = 1070;
        nextDocument = 30000001;
    }

    @AfterEach
    void dropTemporaryConstraint() {
        jdbc.execute("ALTER TABLE member_guardians DROP CONSTRAINT IF EXISTS ck_us9_falla");
    }

    // ------------------------------------------------------------------
    //  Listado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Datos de los responsables: cada vínculo trae la relación, si es primario y los datos de la persona")
    void datosDeLosResponsables() {
        createAdult("Otra", "Persona"); // corre los ids de personas para que no coincidan con los de vínculos
        long member = createMinorMember("Rodrigo Emanuel", "Sosa Bianchi");
        long gabriela = createPerson("Gabriela Noemí", "Bianchi", today.minusYears(40),
                "gabriela.bianchi@correo.com.ar", "351 602-7734");
        long marcelo = createPerson("Marcelo Fabián", "Sosa", today.minusYears(42),
                "marcelo.sosa@correo.com.ar", "351 415-2280");
        long primary = link(member, gabriela, "Madre", true);
        long secondary = link(member, marcelo, "Padre", false);

        HttpResponse<String> response = staff.get(guardians(member));

        assertThat(response.statusCode()).isEqualTo(200);
        List<Map<String, Object>> list = JsonPath.read(response.body(), "$");
        assertThat(list).hasSize(2);
        Map<String, Object> g = byLink(list, primary);
        assertThat(g.get("relationship")).isEqualTo("Madre");
        assertThat(g.get("isPrimary")).isEqualTo(true);
        Map<String, Object> p = (Map<String, Object>) g.get("person");
        assertThat(((Number) p.get("id")).longValue()).isEqualTo(gabriela);
        assertThat(p.get("firstName")).isEqualTo("Gabriela Noemí");
        assertThat(p.get("lastName")).isEqualTo("Bianchi");
        assertThat(p.get("email")).isEqualTo("gabriela.bianchi@correo.com.ar");
        assertThat(p.get("phone")).isEqualTo("351 602-7734");
        Map<String, Object> m = byLink(list, secondary);
        assertThat(m.get("isPrimary")).isEqualTo(false);
        assertThat(m.get("relationship")).isEqualTo("Padre");
    }

    @Test
    @DisplayName("Aviso de dato compartido: cada responsable trae sus otros roles y los socios de los que es responsable")
    void otrosRolesYSociosACargo() {
        long rodrigo = createMinorMember("Rodrigo Emanuel", "Sosa Bianchi");
        long lucia = createMinorMember("Lucía Belén", "Sosa Bianchi");
        long gabriela = createAdult("Gabriela Noemí", "Bianchi");
        createMember(gabriela, "ACTIVE");
        jdbc.update("INSERT INTO teachers (person_id, is_active) VALUES (?, true)", gabriela);
        long marcelo = createAdult("Marcelo Fabián", "Sosa");
        long linkGabriela = link(rodrigo, gabriela, "Madre", true);
        link(lucia, gabriela, "Madre", true);
        long linkMarcelo = link(rodrigo, marcelo, "Padre", false);

        List<Map<String, Object>> list = JsonPath.read(staff.get(guardians(rodrigo)).body(), "$");

        Map<String, Object> g = byLink(list, linkGabriela);
        assertThat((List<String>) g.get("otherRoles")).containsExactlyInAnyOrder("MEMBER", "TEACHER");
        List<Map<String, Object>> of = (List<Map<String, Object>>) g.get("guardianOf");
        assertThat(of).extracting(x -> ((Number) x.get("memberId")).longValue())
                .containsExactlyInAnyOrder(rodrigo, lucia);
        assertThat(of).extracting(x -> x.get("firstName")).contains("Lucía Belén");
        Map<String, Object> s = byLink(list, linkMarcelo);
        assertThat((List<String>) s.get("otherRoles")).isEmpty();
        assertThat((List<Map<String, Object>>) s.get("guardianOf"))
                .extracting(x -> ((Number) x.get("memberId")).longValue()).containsExactly(rodrigo);
    }

    // ------------------------------------------------------------------
    //  Vincular
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Buscar una persona ya cargada: encuentra profesores, terceros y responsables de otros socios")
    void buscarPersonaCargada() {
        long teacher = createAdult("Ricardo Alfredo", "Sosa");
        jdbc.update("INSERT INTO teachers (person_id, is_active) VALUES (?, true)", teacher);
        long thirdParty = createAdult("Julio", "Sosa");
        jdbc.update("INSERT INTO third_parties (legal_name, person_id, is_active) VALUES ('Sosa Julio', ?, true)",
                thirdParty);
        long guardian = createAdult("Norma Beatriz", "Sosa");
        link(createMinorMember("Tomás", "Paz"), guardian, "Abuela", true);

        List<Integer> ids = JsonPath.read(staff.get("/api/people/search?q=sosa").body(), "$[*].id");

        assertThat(ids).extracting(Integer::longValue).contains(teacher, thirdParty, guardian);
    }

    @Test
    @DisplayName("Vincular a alguien que ya existe: queda como responsable secundario, sin crear otra persona")
    void vincularPersonaExistente() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        link(member, createAdult("Gabriela", "Bianchi"), "Madre", true);
        long norma = createAdult("Norma Beatriz", "Sosa");
        long peopleBefore = countPeople();

        HttpResponse<String> response = staff.post(guardians(member), linkExisting(norma, null, "Abuela"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith(guardians(member) + "/" + id));
        assertThat((Boolean) JsonPath.read(response.body(), "$.isPrimary")).isFalse();
        assertThat(((Number) JsonPath.read(response.body(), "$.person.id")).longValue()).isEqualTo(norma);
        Map<String, Object> row = linkRow(id);
        assertThat(((Number) row.get("member_id")).longValue()).isEqualTo(member);
        assertThat(((Number) row.get("guardian_person_id")).longValue()).isEqualTo(norma);
        assertThat(row.get("relationship")).isEqualTo("Abuela");
        assertThat(countPeople()).isEqualTo(peopleBefore);
    }

    @Test
    @DisplayName("Completar datos faltantes: lo que se completa al vincular queda guardado en la persona")
    void completarDatosFaltantes() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long norma = createPerson("Norma Beatriz", "Sosa", null, "norma.sosa@correo.com.ar", null);

        HttpResponse<String> response = staff.post(guardians(member), linkExisting(norma, """
                { "birthDate": "1958-03-14", "email": null, "phone": "351 600-1122" }""", "Abuela"));

        assertThat(response.statusCode()).isEqualTo(201);
        Map<String, Object> p = personRow(norma);
        assertThat(p.get("birth_date").toString()).isEqualTo("1958-03-14");
        assertThat(p.get("phone")).isEqualTo("351 600-1122");
        assertThat(p.get("email")).isEqualTo("norma.sosa@correo.com.ar");
    }

    @Test
    @DisplayName("Completar datos faltantes: si sigue faltando el teléfono se rechaza y no se vincula")
    void datosFaltantesSinCompletar() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long norma = createPerson("Norma Beatriz", "Sosa", today.minusYears(68), "norma.sosa@correo.com.ar", null);

        HttpResponse<String> response = staff.post(guardians(member), linkExisting(norma, null, null));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("complete.phone");
        assertThat(countLinks(member)).isZero();
    }

    @Test
    @DisplayName("Crear una persona nueva: crea la persona y el vínculo en una sola operación")
    void crearPersonaNueva() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long peopleBefore = countPeople();

        HttpResponse<String> response = staff.post(guardians(member), linkNew("Claudia", "Pereyra", "27631044",
                LocalDate.of(1979, 8, 2), "claudia.pereyra@correo.com.ar", "351 444-5566", "Tía", false));

        assertThat(response.statusCode()).isEqualTo(201);
        long person = ((Number) JsonPath.read(response.body(), "$.person.id")).longValue();
        assertThat(countPeople()).isEqualTo(peopleBefore + 1);
        Map<String, Object> p = personRow(person);
        assertThat(p.get("last_name")).isEqualTo("Pereyra");
        assertThat(p.get("document_number")).isEqualTo("27631044");
        assertThat(p.get("email")).isEqualTo("claudia.pereyra@correo.com.ar");
        assertThat(p.get("phone")).isEqualTo("351 444-5566");
        assertThat(countLinks(member)).isEqualTo(1);
    }

    @Test
    @DisplayName("Crear una persona nueva: sin email ni teléfono se rechaza y no se crea nada")
    void crearPersonaNuevaSinContacto() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long peopleBefore = countPeople();

        HttpResponse<String> response = staff.post(guardians(member), linkNew("Claudia", "Pereyra", "27631044",
                LocalDate.of(1979, 8, 2), null, null, null, false));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields"))
                .contains("person.email", "person.phone");
        assertThat(countPeople()).isEqualTo(peopleBefore);
        assertThat(countLinks(member)).isZero();
    }

    @Test
    @DisplayName("Documento repetido al crear: se rechaza, informa quién lo tiene y no crea nada")
    void documentoRepetidoAlCrear() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long holder = createPersonWithDocument("Claudia Beatriz", "Pereyra", "27631044");
        long peopleBefore = countPeople();

        HttpResponse<String> response = staff.post(guardians(member), linkNew("Claudia", "Pereira", "27631044",
                LocalDate.of(1979, 8, 2), "otra@correo.com.ar", "351 444-5566", null, false));

        Errors.verify(response, 409, "DUPLICATE_DOCUMENT");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields"))
                .containsExactly("person.documentNumber");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.person.id")).longValue()).isEqualTo(holder);
        assertThat((String) JsonPath.read(response.body(), "$.details.person.lastName")).isEqualTo("Pereyra");
        assertThat(countPeople()).isEqualTo(peopleBefore);
        assertThat(countLinks(member)).isZero();
    }

    @Test
    @DisplayName("Posible duplicado por mail: avisa con la persona encontrada y, si se confirma, crea igual")
    void posibleDuplicadoPorMail() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long norma = createPerson("Norma Beatriz", "Sosa", today.minusYears(68), "norma.sosa@correo.com.ar",
                "351 600-1122");
        long peopleBefore = countPeople();
        String request = linkNew("Norma", "Sosa", "14551299", LocalDate.of(1958, 3, 14),
                "norma.sosa@correo.com.ar", "351 600-1122", "Abuela", false);

        HttpResponse<String> warning = staff.post(guardians(member), request);

        Errors.verify(warning, 409, "POSSIBLE_DUPLICATE_EMAIL");
        assertThat(((Number) JsonPath.read(warning.body(), "$.details.person.id")).longValue()).isEqualTo(norma);
        assertThat((String) JsonPath.read(warning.body(), "$.details.person.lastName")).isEqualTo("Sosa");
        assertThat(countPeople()).isEqualTo(peopleBefore);
        assertThat(countLinks(member)).isZero();

        HttpResponse<String> confirmed = staff.post(guardians(member), linkNew("Norma", "Sosa", "14551299",
                LocalDate.of(1958, 3, 14), "norma.sosa@correo.com.ar", "351 600-1122", "Abuela", true));

        assertThat(confirmed.statusCode()).isEqualTo(201);
        assertThat(countPeople()).isEqualTo(peopleBefore + 1);
        assertThat(((Number) JsonPath.read(confirmed.body(), "$.person.id")).longValue()).isNotEqualTo(norma);
    }

    @Test
    @DisplayName("Responsable menor de edad: se rechaza al crear, al completar la fecha y si ya era menor; 18 justos se acepta")
    void responsableMenorDeEdad() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        LocalDate seventeen = today.minusYears(18).plusDays(1);

        HttpResponse<String> created = staff.post(guardians(member), linkNew("Ezequiel", "Sosa", "49870226",
                seventeen, "eze@correo.com.ar", "351 111-2233", null, false));
        Errors.verify(created, 400, "GUARDIAN_UNDERAGE");
        assertThat((List<String>) JsonPath.read(created.body(), "$.details.fields")).contains("person.birthDate");

        long noDate = createPerson("Julieta", "Sosa", null, "juli@correo.com.ar", "351 222-3344");
        HttpResponse<String> completed = staff.post(guardians(member), linkExisting(noDate,
                "{ \"birthDate\": \"" + seventeen + "\", \"email\": null, \"phone\": null }", null));
        Errors.verify(completed, 400, "GUARDIAN_UNDERAGE");
        assertThat((List<String>) JsonPath.read(completed.body(), "$.details.fields")).contains("complete.birthDate");
        assertThat(personRow(noDate).get("birth_date")).isNull();

        long minor = createPerson("Martín", "Sosa", today.minusYears(16), "martin@correo.com.ar", "351 333-4455");
        Errors.verify(staff.post(guardians(member), linkExisting(minor, null, null)), 400, "GUARDIAN_UNDERAGE");
        assertThat(countLinks(member)).isZero();

        long justEighteen = createPerson("Paula", "Sosa", today.minusYears(18), "paula@correo.com.ar",
                "351 444-5566");
        assertThat(staff.post(guardians(member), linkExisting(justEighteen, null, null)).statusCode())
                .isEqualTo(201);
    }

    @Test
    @DisplayName("Responsable menor de edad: sin fecha de nacimiento y sin completarla se rechaza")
    void sinFechaDeNacimientoSinCompletar() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long noDate = createPerson("Julieta", "Sosa", null, "juli@correo.com.ar", "351 222-3344");

        HttpResponse<String> response = staff.post(guardians(member), linkExisting(noDate, null, null));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("complete.birthDate");
        assertThat(countLinks(member)).isZero();
    }

    @Test
    @DisplayName("Responsable menor de edad: al editar, una fecha que lo hace menor se rechaza y no se guarda nada")
    void editarFechaQueLoHaceMenor() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long gabriela = createPerson("Gabriela", "Bianchi", LocalDate.of(1985, 6, 1), "gaby@correo.com.ar",
                "351 602-7734");
        long id = link(member, gabriela, "Madre", true);

        HttpResponse<String> response = staff.put(guardians(member) + "/" + id, edit("Gabriela", "Bianchi",
                documentOf(gabriela), today.minusYears(16), "gaby@correo.com.ar", "351 602-7734", "Madre"));

        Errors.verify(response, 400, "GUARDIAN_UNDERAGE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).contains("person.birthDate");
        assertThat(personRow(gabriela).get("birth_date").toString()).isEqualTo("1985-06-01");
    }

    @Test
    @DisplayName("No puede ser responsable de sí mismo: vincular al propio socio se rechaza")
    void noPuedeSerResponsableDeSiMismo() {
        // Con todos los datos de un responsable, para que lo único que falle sea que es el propio socio.
        long person = createPerson("Rodrigo", "Sosa Bianchi", today.minusYears(14), "rodrigo@correo.com.ar",
                "351 602-0000");
        long member = createMember(person, "ACTIVE");

        Errors.verify(staff.post(guardians(member), linkExisting(person, null, null)), 409, "GUARDIAN_IS_MEMBER");
        assertThat(countLinks(member)).isZero();
    }

    @Test
    @DisplayName("Ya vinculado: vincular otra vez al mismo responsable se rechaza")
    void yaVinculado() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long gabriela = createAdult("Gabriela", "Bianchi");
        link(member, gabriela, "Madre", true);

        Errors.verify(staff.post(guardians(member), linkExisting(gabriela, null, "Madre")), 409, "ALREADY_GUARDIAN");
        assertThat(countLinks(member)).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    //  Editar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Editar datos desde aquí: se corrigen la persona y la relación, y la relación solo con este socio")
    void editarDatos() {
        long rodrigo = createMinorMember("Rodrigo", "Sosa Bianchi");
        long tomas = createMinorMember("Tomás", "Paz");
        long norma = createAdult("Norma", "Sosa");
        long id = link(rodrigo, norma, "Abuela", true);
        long other = link(tomas, norma, "Tía", true);
        long peopleBefore = countPeople();

        HttpResponse<String> response = staff.put(guardians(rodrigo) + "/" + id, edit("Norma Beatriz", "Sosa",
                "14551209", LocalDate.of(1958, 3, 14), "norma.sosa@correo.com.ar", "351 600-1122", "Abuela materna"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.relationship")).isEqualTo("Abuela materna");
        Map<String, Object> p = personRow(norma);
        assertThat(p.get("first_name")).isEqualTo("Norma Beatriz");
        assertThat(p.get("document_number")).isEqualTo("14551209");
        assertThat(p.get("birth_date").toString()).isEqualTo("1958-03-14");
        assertThat(p.get("email")).isEqualTo("norma.sosa@correo.com.ar");
        assertThat(p.get("phone")).isEqualTo("351 600-1122");
        assertThat(countPeople()).isEqualTo(peopleBefore);
        assertThat(linkRow(id).get("relationship")).isEqualTo("Abuela materna");
        assertThat(linkRow(other).get("relationship")).isEqualTo("Tía");
    }

    @Test
    @DisplayName("Documento repetido al editar: se rechaza con el de otra persona; con el suyo propio se guarda")
    void documentoRepetidoAlEditar() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long holder = createPersonWithDocument("Claudia Beatriz", "Pereyra", "27631044");
        long norma = createAdult("Norma", "Sosa");
        String own = documentOf(norma);
        long id = link(member, norma, "Abuela", true);

        HttpResponse<String> repeated = staff.put(guardians(member) + "/" + id, edit("Norma", "Sosa", "27631044",
                LocalDate.of(1958, 3, 14), "norma@correo.com.ar", "351 600-1122", "Abuela"));

        Errors.verify(repeated, 409, "DUPLICATE_DOCUMENT");
        assertThat(((Number) JsonPath.read(repeated.body(), "$.details.person.id")).longValue()).isEqualTo(holder);
        assertThat(personRow(norma).get("document_number")).isEqualTo(own);

        HttpResponse<String> ownDocument = staff.put(guardians(member) + "/" + id, edit("Norma Beatriz", "Sosa", own,
                LocalDate.of(1958, 3, 14), "norma@correo.com.ar", "351 600-1122", "Abuela"));
        assertThat(ownDocument.statusCode()).isEqualTo(200);
        assertThat(personRow(norma).get("first_name")).isEqualTo("Norma Beatriz");
    }

    @Test
    @DisplayName("Un solo primario: al pasar otro a primario, el anterior deja de serlo")
    void unSoloPrimario() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long primary = link(member, createAdult("Gabriela", "Bianchi"), "Madre", true);
        long secondary = link(member, createAdult("Marcelo", "Sosa"), "Padre", false);

        HttpResponse<String> response = staff.post(guardians(member) + "/" + secondary + "/make-primary", "");

        assertThat(response.statusCode()).isEqualTo(200);
        List<Map<String, Object>> list = JsonPath.read(response.body(), "$");
        assertThat(byLink(list, secondary).get("isPrimary")).isEqualTo(true);
        assertThat(byLink(list, primary).get("isPrimary")).isEqualTo(false);
        assertThat(linkRow(secondary).get("is_primary")).isEqualTo(true);
        assertThat(linkRow(primary).get("is_primary")).isEqualTo(false);
    }

    @Test
    @DisplayName("Cambio de primario con deuda: los cargos ya emitidos siguen a nombre del anterior")
    void cambioDePrimarioConDeuda() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long gabriela = createAdult("Gabriela", "Bianchi");
        link(member, gabriela, "Madre", true);
        long secondary = link(member, createAdult("Marcelo", "Sosa"), "Padre", false);
        long charge = createPendingCharge(member, gabriela);

        assertThat(staff.post(guardians(member) + "/" + secondary + "/make-primary", "").statusCode()).isEqualTo(200);

        assertThat(jdbc.queryForObject("SELECT billed_to_person_id FROM charges WHERE id = ?", Long.class, charge))
                .isEqualTo(gabriela);
    }

    // ------------------------------------------------------------------
    //  Desvincular
    // ------------------------------------------------------------------

    @Test
    @DisplayName("No quedarse sin ninguno: desvincular al único responsable se rechaza")
    void noQuedarseSinNinguno() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long id = link(member, createAdult("Gabriela", "Bianchi"), "Madre", true);

        Errors.verify(staff.delete(guardians(member) + "/" + id), 409, "LAST_GUARDIAN");
        assertThat(countLinks(member)).isEqualTo(1);
    }

    @Test
    @DisplayName("Quitar un responsable: se borra el vínculo secundario, la persona sigue y el primario no cambia")
    void quitarUnResponsable() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long primary = link(member, createAdult("Gabriela", "Bianchi"), "Madre", true);
        long marcelo = createAdult("Marcelo", "Sosa");
        long secondary = link(member, marcelo, "Padre", false);

        HttpResponse<String> response = staff.delete(guardians(member) + "/" + secondary);

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member_guardians WHERE id = ?", Long.class, secondary))
                .isZero();
        assertThat(personRow(marcelo).get("last_name")).isEqualTo("Sosa");
        assertThat(linkRow(primary).get("is_primary")).isEqualTo(true);
    }

    @Test
    @DisplayName("Quitar el primario: sin elegir el nuevo se rechaza; eligiéndolo, pasa a ser el primario")
    void quitarElPrimario() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long primary = link(member, createAdult("Gabriela", "Bianchi"), "Madre", true);
        long marcelo = link(member, createAdult("Marcelo", "Sosa"), "Padre", false);
        long norma = link(member, createAdult("Norma", "Sosa"), "Abuela", false);
        long elsewhere = link(createMinorMember("Tomás", "Paz"), createAdult("Laura", "Paz"), "Madre", true);

        HttpResponse<String> missing = staff.delete(guardians(member) + "/" + primary);
        Errors.verify(missing, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(missing.body(), "$.details.fields")).contains("newPrimaryId");
        Errors.verify(staff.delete(guardians(member) + "/" + primary + "?newPrimaryId=" + elsewhere),
                400, "VALIDATION_ERROR");
        assertThat(countLinks(member)).isEqualTo(3);

        HttpResponse<String> response = staff.delete(guardians(member) + "/" + primary + "?newPrimaryId=" + norma);

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(countLinks(member)).isEqualTo(2);
        assertThat(linkRow(norma).get("is_primary")).isEqualTo(true);
        assertThat(linkRow(marcelo).get("is_primary")).isEqualTo(false);
    }

    // ------------------------------------------------------------------
    //  Otros
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Socio dado de baja: igual se le pueden administrar los responsables")
    void socioDadoDeBaja() {
        long person = createPerson("Rodrigo", "Sosa Bianchi", today.minusYears(14), null, null);
        long member = createMember(person, "INACTIVE");
        link(member, createAdult("Gabriela", "Bianchi"), "Madre", true);

        HttpResponse<String> response = staff.post(guardians(member), linkExisting(createAdult("Marcelo", "Sosa"),
                null, "Padre"));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(countLinks(member)).isEqualTo(2);
    }

    @Test
    @DisplayName("Solo para menores: a un socio mayor no se le pueden vincular, editar, pasar a primario ni quitar responsables")
    void soloParaMenores() {
        long person = createPerson("Lucas", "Villalba", today.minusYears(18), null, null);
        long member = createMember(person, "ACTIVE");
        long gabriela = createAdult("Gabriela", "Bianchi");
        String emailBefore = (String) personRow(gabriela).get("email");
        long old = link(member, gabriela, "Madre", true); // de cuando era menor
        long marcelo = link(member, createAdult("Marcelo", "Sosa"), "Padre", false);

        Errors.verify(staff.post(guardians(member), linkExisting(createAdult("Norma", "Sosa"), null, null)),
                409, "MEMBER_NOT_MINOR");
        Errors.verify(staff.put(guardians(member) + "/" + old, edit("Gabriela", "Bianchi", documentOf(gabriela),
                LocalDate.of(1980, 1, 1), "gaby@correo.com.ar", "351 602-7734", "Madre")), 409, "MEMBER_NOT_MINOR");
        Errors.verify(staff.post(guardians(member) + "/" + marcelo + "/make-primary", ""), 409, "MEMBER_NOT_MINOR");
        Errors.verify(staff.delete(guardians(member) + "/" + marcelo), 409, "MEMBER_NOT_MINOR");
        assertThat(countLinks(member)).isEqualTo(2);
        assertThat(linkRow(old).get("is_primary")).isEqualTo(true);
        assertThat(personRow(gabriela).get("email")).isEqualTo(emailBefore);
    }

    @Test
    @DisplayName("Atomicidad: si falla el vínculo, la persona nueva tampoco queda creada")
    void atomicidad() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long peopleBefore = countPeople();
        // Restricción temporal para forzar que falle la escritura del vínculo, después de crear la persona.
        jdbc.execute("ALTER TABLE member_guardians ADD CONSTRAINT ck_us9_falla "
                + "CHECK (relationship IS DISTINCT FROM 'FALLA-US9') NOT VALID");

        HttpResponse<String> response = staff.post(guardians(member), linkNew("Claudia", "Pereyra", "27631044",
                LocalDate.of(1979, 8, 2), "claudia@correo.com.ar", "351 444-5566", "FALLA-US9", false));

        assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
        assertThat(countPeople()).isEqualTo(peopleBefore);
        assertThat(countLinks(member)).isZero();
    }

    @Test
    @DisplayName("Solo la secretaría y el administrador: el contador no puede hacer ninguna de las acciones")
    void soloSecretariaYAdministrador() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long gabriela = createAdult("Gabriela", "Bianchi");
        long primary = link(member, gabriela, "Madre", true);
        long secondary = link(member, createAdult("Marcelo", "Sosa"), "Padre", false);
        long norma = createAdult("Norma", "Sosa");
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client accountant = loggedIn("contador@gmail.com");

        Errors.verify(accountant.post(guardians(member), linkExisting(norma, null, null)), 403, "FORBIDDEN");
        Errors.verify(accountant.put(guardians(member) + "/" + primary, edit("Otra", "Bianchi", documentOf(gabriela),
                LocalDate.of(1980, 1, 1), "gaby@correo.com.ar", "351 602-7734", "Madre")), 403, "FORBIDDEN");
        Errors.verify(accountant.post(guardians(member) + "/" + secondary + "/make-primary", ""), 403, "FORBIDDEN");
        Errors.verify(accountant.delete(guardians(member) + "/" + secondary), 403, "FORBIDDEN");
        assertThat(countLinks(member)).isEqualTo(2);
        assertThat(linkRow(primary).get("is_primary")).isEqualTo(true);
        assertThat(personRow(gabriela).get("first_name")).isEqualTo("Gabriela");

        assertThat(loggedIn("admin@gmail.com").post(guardians(member), linkExisting(norma, null, null)).statusCode())
                .isEqualTo(201);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Persona al vincular: personId y person juntos o ninguno responden VALIDATION_ERROR")
    void personaAlVincular() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        long norma = createAdult("Norma", "Sosa");

        Errors.verify(staff.post(guardians(member), """
                { "personId": %d,
                  "person": { "firstName": "Otra", "lastName": "Persona", "documentType": "DNI",
                              "documentNumber": "40111222", "birthDate": "1990-01-01",
                              "email": "otra@correo.com.ar", "phone": "351 000-0000", "address": null },
                  "complete": null, "relationship": null, "allowDuplicateEmail": false }
                """.formatted(norma)), 400, "VALIDATION_ERROR");
        Errors.verify(staff.post(guardians(member), """
                { "personId": null, "person": null, "complete": null, "relationship": null,
                  "allowDuplicateEmail": false }
                """), 400, "VALIDATION_ERROR");
        assertThat(countLinks(member)).isZero();
    }

    @Test
    @DisplayName("Vincular a un socio sin responsables: el primero entra como primario")
    void primeroEntraComoPrimario() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");

        HttpResponse<String> response = staff.post(guardians(member),
                linkExisting(createAdult("Gabriela", "Bianchi"), null, "Madre"));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isPrimary")).isTrue();
    }

    @Test
    @DisplayName("Inexistentes: socio inexistente responde MEMBER_NOT_FOUND; vínculo de otro socio, GUARDIAN_NOT_FOUND")
    void inexistentes() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");
        link(member, createAdult("Gabriela", "Bianchi"), "Madre", true);
        long elsewhere = link(createMinorMember("Tomás", "Paz"), createAdult("Laura", "Paz"), "Madre", false);
        link(createMinorMember("Ana", "Paz"), createAdult("Pedro", "Paz"), "Padre", true);

        Errors.verify(staff.get(guardians(9999)), 404, "MEMBER_NOT_FOUND");
        Errors.verify(staff.post(guardians(9999), linkExisting(createAdult("Norma", "Sosa"), null, null)),
                404, "MEMBER_NOT_FOUND");
        Errors.verify(staff.post(guardians(member) + "/" + elsewhere + "/make-primary", ""),
                404, "GUARDIAN_NOT_FOUND");
        Errors.verify(staff.delete(guardians(member) + "/" + elsewhere), 404, "GUARDIAN_NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member_guardians WHERE id = ?", Long.class, elsewhere))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("Sin sesión: vincular responde 401 UNAUTHENTICATED")
    void sinSesion() {
        long member = createMinorMember("Rodrigo", "Sosa Bianchi");

        Errors.verify(new Client(port).post(guardians(member),
                linkExisting(createAdult("Gabriela", "Bianchi"), null, null)), 401, "UNAUTHENTICATED");
        assertThat(countLinks(member)).isZero();
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String guardians(long memberId) {
        return "/api/members/" + memberId + "/guardians";
    }

    private static String json(Object value) {
        if (value == null) {
            return "null";
        }
        return value instanceof String || value instanceof LocalDate ? "\"" + value + "\"" : value.toString();
    }

    private static String linkExisting(long personId, String complete, String relationship) {
        return """
                { "personId": %d, "person": null, "complete": %s, "relationship": %s, "allowDuplicateEmail": false }
                """.formatted(personId, complete == null ? "null" : complete, json(relationship));
    }

    private static String linkNew(String firstName, String lastName, String documentNumber, LocalDate birthDate,
            String email, String phone, String relationship, boolean allowDuplicateEmail) {
        return """
                { "personId": null,
                  "person": { "firstName": %s, "lastName": %s, "documentType": "DNI", "documentNumber": %s,
                              "birthDate": %s, "email": %s, "phone": %s, "address": null },
                  "complete": null, "relationship": %s, "allowDuplicateEmail": %s }
                """.formatted(json(firstName), json(lastName), json(documentNumber), json(birthDate), json(email),
                json(phone), json(relationship), allowDuplicateEmail);
    }

    private static String edit(String firstName, String lastName, String documentNumber, LocalDate birthDate,
            String email, String phone, String relationship) {
        return """
                { "person": { "firstName": %s, "lastName": %s, "documentType": "DNI", "documentNumber": %s,
                              "birthDate": %s, "email": %s, "phone": %s, "address": null },
                  "relationship": %s }
                """.formatted(json(firstName), json(lastName), json(documentNumber), json(birthDate), json(email),
                json(phone), json(relationship));
    }

    private Map<String, Object> byLink(List<Map<String, Object>> list, long linkId) {
        List<Map<String, Object>> found = list.stream()
                .filter(g -> ((Number) g.get("id")).longValue() == linkId).toList();
        assertThat(found).as("el vínculo %d en la respuesta", linkId).hasSize(1);
        return found.get(0);
    }

    private long countPeople() {
        return jdbc.queryForObject("SELECT count(*) FROM people", Long.class);
    }

    private long countLinks(long memberId) {
        return jdbc.queryForObject("SELECT count(*) FROM member_guardians WHERE member_id = ?", Long.class, memberId);
    }

    private Map<String, Object> linkRow(long id) {
        return jdbc.queryForMap("SELECT * FROM member_guardians WHERE id = ?", id);
    }

    private Map<String, Object> personRow(long id) {
        return jdbc.queryForMap("SELECT * FROM people WHERE id = ?", id);
    }

    private String documentOf(long personId) {
        return jdbc.queryForObject("SELECT document_number FROM people WHERE id = ?", String.class, personId);
    }

    private long createPerson(String firstName, String lastName, LocalDate birthDate, String email, String phone) {
        return jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, document_type, document_number, birth_date, email, phone) "
                        + "VALUES (?, ?, 'DNI', ?, ?, ?, ?) RETURNING id",
                Long.class, firstName, lastName, String.valueOf(nextDocument++),
                birthDate == null ? null : Date.valueOf(birthDate), email, phone);
    }

    private long createPersonWithDocument(String firstName, String lastName, String documentNumber) {
        return jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, document_type, document_number, birth_date) "
                        + "VALUES (?, ?, 'DNI', ?, DATE '1979-08-02') RETURNING id",
                Long.class, firstName, lastName, documentNumber);
    }

    /** Un adulto con todos los datos que un responsable tiene que tener (fecha de nacimiento, email y teléfono). */
    private long createAdult(String firstName, String lastName) {
        int document = nextDocument;
        return createPerson(firstName, lastName, today.minusYears(40), "persona" + document + "@correo.com.ar",
                "351 " + document % 1000 + "-" + document % 10000);
    }

    private long createMember(long personId, String status) {
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on, left_on) "
                        + "VALUES (?, ?, ?, CAST(? AS member_status), DATE '2020-01-01', "
                        + "CASE WHEN ? = 'INACTIVE' THEN DATE '2025-06-30' END) RETURNING id",
                Long.class, personId, nextMemberNumber++, category, status, status);
    }

    private long createMinorMember(String firstName, String lastName) {
        return createMember(createPerson(firstName, lastName, today.minusYears(14), null, null), "ACTIVE");
    }

    private long link(long memberId, long personId, String relationship, boolean primary) {
        return jdbc.queryForObject(
                "INSERT INTO member_guardians (member_id, guardian_person_id, relationship, is_primary) "
                        + "VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, memberId, personId, relationship, primary);
    }

    private long createPendingCharge(long memberId, long billedTo) {
        long account = jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                        + "VALUES ('4.1.1.01.001', 'Cuotas sociales', 'INCOME', true, true) RETURNING id", Long.class);
        long concept = jdbc.queryForObject(
                "INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                        + "VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, category);
        long period = jdbc.queryForObject(
                "INSERT INTO billing_periods (year, month, due_date) VALUES (2026, 3, DATE '2026-03-10') RETURNING id",
                Long.class);
        return jdbc.queryForObject(
                "INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, concept_id, "
                        + "description, amount, income_account_id) "
                        + "VALUES (?, ?, ?, 'MEMBERSHIP', ?, 'Cuota marzo 2026', 9000, ?) RETURNING id",
                Long.class, period, memberId, billedTo, concept, account);
    }
}
