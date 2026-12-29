package ar.org.centroblancoynegro.gestion.evaluacion.us4;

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
 * Tests ocultos de la US-4 · Editar los datos de un socio.
 *
 * Son de caja negra: socios, personas, profesores, terceros y responsables se
 * cargan con SQL directo, la edición se pide por HTTP y después se mira la base
 * para confirmar qué quedó guardado.
 *
 * Datos base: la categoría Activo; el socio Marcelo Sosa (N° 1078, alta el
 * 12/03/2015), de 45 años, con todos sus datos.
 *
 * Que el número y la fecha de alta no se puedan editar en la pantalla, que no
 * se pueda guardar sin cambios, el aviso de datos compartidos, el aviso de
 * categoría que no corresponde a la edad y que la acción no se ofrezca a otros
 * roles van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-4 · Editar los datos de un socio")
class US4EditarLosDatosDeUnSocioTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final LocalDate JOINED = LocalDate.of(2015, 3, 12);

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

    long sosaPerson;

    long sosa;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (socios, responsables, profesores, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, third_parties, "
                + "disciplines, billable_concepts, billing_periods RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        category = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES ('Activo', true) RETURNING id", Long.class);
        nextMemberNumber = 1078;
        nextDocument = 28456001;
        sosaPerson = createAdult("Marcelo", "Sosa");
        sosa = createMember(sosaPerson, "ACTIVE");
    }

    // ------------------------------------------------------------------
    //  Edición
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Edición válida: los datos personales y de contacto quedan guardados, y la respuesta es la ficha con ellos")
    void edicionValida() {
        LocalDate birth = today.minusYears(46).minusDays(3);
        String body = person("Marcelo Fabián", "Sosa Bianchi", "LC", "11222333", birth,
                "marcelo.sosa@correo.com.ar", "2926 41-5566", "Av. Colón 1250");

        HttpResponse<String> response = update(staff, sosa, body, null);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.id")).longValue()).isEqualTo(sosa);
        assertThat((String) JsonPath.read(response.body(), "$.person.firstName")).isEqualTo("Marcelo Fabián");
        assertThat((String) JsonPath.read(response.body(), "$.person.lastName")).isEqualTo("Sosa Bianchi");
        assertThat((String) JsonPath.read(response.body(), "$.person.birthDate")).isEqualTo(birth.toString());
        Map<String, Object> row = personRow(sosaPerson);
        assertThat(row).containsEntry("first_name", "Marcelo Fabián").containsEntry("last_name", "Sosa Bianchi")
                .containsEntry("document_number", "11222333").containsEntry("email", "marcelo.sosa@correo.com.ar")
                .containsEntry("phone", "2926 41-5566").containsEntry("address", "Av. Colón 1250");
        assertThat(String.valueOf(row.get("document_type"))).isEqualTo("LC");
        assertThat(row.get("birth_date").toString()).isEqualTo(birth.toString());
        assertThat(countPeople()).isEqualTo(1);
    }

    @Test
    @DisplayName("Edición válida: a un socio que no es responsable de nadie se le pueden borrar el mail, el teléfono y la dirección")
    void borrarDatosDeContacto() {
        HttpResponse<String> response = update(staff, sosa,
                person("Marcelo", "Sosa", "DNI", documentOf(sosaPerson), today.minusYears(45), null, null, null), null);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        Map<String, Object> row = personRow(sosaPerson);
        assertThat(row.get("email")).isNull();
        assertThat(row.get("phone")).isNull();
        assertThat(row.get("address")).isNull();
    }

    @Test
    @DisplayName("Datos no modificables: si el pedido trae número de socio o fecha de alta, no se cambian")
    void datosNoModificables() {
        String body = "{\"memberNumber\": 9999, \"joinedOn\": \"2024-01-01\", \"person\": "
                + person("Marcelo", "Sosa", "DNI", documentOf(sosaPerson), today.minusYears(45),
                        "otro@correo.com.ar", "2926 40-0000", null)
                + ", \"guardian\": null}";

        staff.put(url(sosa), body);

        Map<String, Object> row = jdbc.queryForMap("SELECT member_number, joined_on FROM members WHERE id = ?", sosa);
        assertThat(((Number) row.get("member_number")).intValue()).isEqualTo(1078);
        assertThat(row.get("joined_on").toString()).isEqualTo(JOINED.toString());
    }

    @Test
    @DisplayName("Datos mínimos: sin nombre, apellido, fecha de nacimiento ni documento responde VALIDATION_ERROR con los cuatro campos y no guarda nada")
    void datosMinimos() {
        HttpResponse<String> response = update(staff, sosa,
                person("  ", "", "DNI", null, null, "otro@correo.com.ar", null, null), null);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(fields(response)).contains("person.firstName", "person.lastName", "person.birthDate",
                "person.documentNumber");
        assertThat(personRow(sosaPerson)).containsEntry("first_name", "Marcelo").containsEntry("last_name", "Sosa");
        assertThat(personRow(sosaPerson).get("email")).isNotEqualTo("otro@correo.com.ar");
    }

    @Test
    @DisplayName("Documento de otro: el documento de otra persona responde DUPLICATE_DOCUMENT con quién lo tiene y no guarda nada")
    void documentoDeOtro() {
        long other = createPersonWithDocument("Ana", "Gómez", "30111222");
        jdbc.update("INSERT INTO teachers (person_id, is_active) VALUES (?, true)", other);
        String own = documentOf(sosaPerson);

        HttpResponse<String> response = update(staff, sosa,
                person("Marcelo", "Sosa", "DNI", "30111222", today.minusYears(45), null, "2926 40-1111", null), null);

        Errors.verify(response, 409, "DUPLICATE_DOCUMENT");
        assertThat(fields(response)).contains("person.documentNumber");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.person.id")).longValue()).isEqualTo(other);
        assertThat((String) JsonPath.read(response.body(), "$.details.person.firstName")).isEqualTo("Ana");
        assertThat((String) JsonPath.read(response.body(), "$.details.person.lastName")).isEqualTo("Gómez");
        assertThat(documentOf(sosaPerson)).isEqualTo(own);
        assertThat(personRow(sosaPerson).get("phone")).isNotEqualTo("2926 40-1111");
    }

    // ------------------------------------------------------------------
    //  Datos compartidos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Datos compartidos: si la persona es profesor, tercero y responsable, se corrige la misma persona y no se crea otra")
    void datosCompartidos() {
        jdbc.update("INSERT INTO teachers (person_id, is_active) VALUES (?, true)", sosaPerson);
        jdbc.update("INSERT INTO third_parties (legal_name, person_id, is_active) VALUES ('Sosa Marcelo', ?, true)",
                sosaPerson);
        long daughter = createMinorMember("Lucía", "Sosa");
        link(daughter, sosaPerson, "Padre", true);

        HttpResponse<String> response = update(staff, sosa, person("Marcelo Fabián", "Sosa", "DNI",
                documentOf(sosaPerson), today.minusYears(45), "nuevo@correo.com.ar", "2926 49-9999", null), null);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(countPeople()).isEqualTo(2);
        assertThat(personRow(sosaPerson)).containsEntry("first_name", "Marcelo Fabián")
                .containsEntry("email", "nuevo@correo.com.ar");
        assertThat(jdbc.queryForObject("SELECT person_id FROM teachers", Long.class)).isEqualTo(sosaPerson);
        assertThat(jdbc.queryForObject("SELECT person_id FROM third_parties", Long.class)).isEqualTo(sosaPerson);
        assertThat(jdbc.queryForObject("SELECT guardian_person_id FROM member_guardians WHERE member_id = ?",
                Long.class, daughter)).isEqualTo(sosaPerson);
    }

    @Test
    @DisplayName("Datos compartidos: la ficha trae los otros roles de la persona y los socios de los que es responsable")
    void otrosRolesEnLaFicha() {
        jdbc.update("INSERT INTO teachers (person_id, is_active) VALUES (?, true)", sosaPerson);
        jdbc.update("INSERT INTO third_parties (legal_name, person_id, is_active) VALUES ('Sosa Marcelo', ?, true)",
                sosaPerson);
        long daughter = createMinorMember("Lucía", "Sosa");
        link(daughter, sosaPerson, "Padre", true);
        long other = createAdult("Ana", "Pereyra");
        createMember(other, "ACTIVE");

        HttpResponse<String> response = staff.get(url(sosa));
        HttpResponse<String> plain = staff.get("/api/members/" + memberOf(other));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((List<String>) JsonPath.read(response.body(), "$.person.otherRoles"))
                .containsExactlyInAnyOrder("TEACHER", "THIRD_PARTY");
        List<Map<String, Object>> guarded = JsonPath.read(response.body(), "$.person.guardianOf");
        assertThat(guarded).hasSize(1);
        assertThat(((Number) guarded.get(0).get("memberId")).longValue()).isEqualTo(daughter);
        assertThat(guarded.get(0)).containsEntry("firstName", "Lucía").containsEntry("lastName", "Sosa");
        assertThat((List<Object>) JsonPath.read(plain.body(), "$.person.otherRoles")).isEmpty();
        assertThat((List<Object>) JsonPath.read(plain.body(), "$.person.guardianOf")).isEmpty();
    }

    @Test
    @DisplayName("Socio inactivo: a un socio dado de baja también se le pueden corregir los datos")
    void socioInactivo() {
        long person = createAdult("Carlos", "Ruiz");
        long member = createMember(person, "INACTIVE");

        HttpResponse<String> response = update(staff, member,
                person("Carlos Alberto", "Ruiz", "DNI", documentOf(person), today.minusYears(40), null, null, null),
                null);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(personRow(person)).containsEntry("first_name", "Carlos Alberto");
        assertThat(jdbc.queryForObject("SELECT status::text FROM members WHERE id = ?", String.class, member))
                .isEqualTo("INACTIVE");
    }

    @Test
    @DisplayName("Datos de un responsable: sin teléfono o sin mail responde VALIDATION_ERROR; de menor de edad, GUARDIAN_UNDERAGE; nada cambia")
    void datosDeUnResponsable() {
        long daughter = createMinorMember("Lucía", "Sosa");
        link(daughter, sosaPerson, "Padre", true);
        String doc = documentOf(sosaPerson);
        LocalDate birth = today.minusYears(45);
        Map<String, Object> before = personRow(sosaPerson);

        HttpResponse<String> noPhone = update(staff, sosa,
                person("Marcelo", "Sosa", "DNI", doc, birth, "persona@correo.com.ar", null, null), null);
        HttpResponse<String> noEmail = update(staff, sosa,
                person("Marcelo", "Sosa", "DNI", doc, birth, null, "2926 40-1234", null), null);
        HttpResponse<String> minor = update(staff, sosa,
                person("Marcelo", "Sosa", "DNI", doc, today.minusYears(16), "persona@correo.com.ar", "2926 40-1234",
                        null), guardianNew("María", "Sosa", "Madre"));

        Errors.verify(noPhone, 400, "VALIDATION_ERROR");
        assertThat(fields(noPhone)).contains("person.phone");
        Errors.verify(noEmail, 400, "VALIDATION_ERROR");
        assertThat(fields(noEmail)).contains("person.email");
        Errors.verify(minor, 400, "GUARDIAN_UNDERAGE");
        assertThat(fields(minor)).contains("person.birthDate");
        assertThat(personRow(sosaPerson)).isEqualTo(before);
    }

    // ------------------------------------------------------------------
    //  Fecha de nacimiento
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Fecha que lo vuelve mayor: un socio menor con responsable pasa a mayor, se guarda y la ficha dice que ya no es menor")
    void fechaQueLoVuelveMayor() {
        long minorPerson = createPerson("Tomás", "Pereyra", today.minusYears(15), null, null);
        long member = createMember(minorPerson, "ACTIVE");
        link(member, createAdult("Laura", "Pereyra"), "Madre", true);

        HttpResponse<String> response = update(staff, member,
                person("Tomás", "Pereyra", "DNI", documentOf(minorPerson), today.minusYears(19), null, null, null),
                null);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isMinor")).isFalse();
        assertThat(personRow(minorPerson).get("birth_date").toString()).isEqualTo(today.minusYears(19).toString());
    }

    @Test
    @DisplayName("Fecha que lo vuelve menor: sin responsables y sin indicar uno responde GUARDIAN_REQUIRED y no guarda la fecha")
    void fechaQueLoVuelveMenorSinResponsable() {
        HttpResponse<String> response = update(staff, sosa,
                person("Marcelo", "Sosa", "DNI", documentOf(sosaPerson), today.minusYears(15), null, null, null),
                null);

        Errors.verify(response, 400, "GUARDIAN_REQUIRED");
        assertThat(personRow(sosaPerson).get("birth_date").toString()).isEqualTo(today.minusYears(45).toString());
        assertThat(countLinks(sosa)).isZero();
    }

    @Test
    @DisplayName("Fecha que lo vuelve menor: con un responsable nuevo se guarda la fecha y el responsable queda creado y como principal")
    void fechaQueLoVuelveMenorConResponsableNuevo() {
        HttpResponse<String> response = update(staff, sosa,
                person("Marcelo", "Sosa", "DNI", documentOf(sosaPerson), today.minusYears(15), null, null, null),
                guardianNew("María", "Sosa", "Madre"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isMinor")).isTrue();
        assertThat(countPeople()).isEqualTo(2);
        Map<String, Object> link = jdbc.queryForMap("SELECT g.relationship, g.is_primary, p.first_name "
                + "FROM member_guardians g JOIN people p ON p.id = g.guardian_person_id WHERE g.member_id = ?", sosa);
        assertThat(link).containsEntry("relationship", "Madre").containsEntry("is_primary", true)
                .containsEntry("first_name", "María");
    }

    @Test
    @DisplayName("Fecha que lo vuelve menor: con una persona ya registrada como responsable, queda vinculada sin crear otra")
    void fechaQueLoVuelveMenorConPersonaExistente() {
        long mother = createAdult("María", "Sosa");

        HttpResponse<String> response = update(staff, sosa,
                person("Marcelo", "Sosa", "DNI", documentOf(sosaPerson), today.minusYears(15), null, null, null),
                "{\"personId\": " + mother + ", \"person\": null, \"relationship\": \"Madre\"}");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(countPeople()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT guardian_person_id FROM member_guardians WHERE member_id = ?",
                Long.class, sosa)).isEqualTo(mother);
    }

    @Test
    @DisplayName("Fecha que lo vuelve menor: si el responsable nuevo no cumple las reglas del alta, se rechaza todo y la fecha no cambia")
    void responsableNuevoInvalido() {
        String guardian = "{\"personId\": null, \"person\": {\"firstName\": \"María\", \"lastName\": \"Sosa\", "
                + "\"documentType\": \"DNI\", \"documentNumber\": \"40999888\", \"birthDate\": \"1980-05-05\", "
                + "\"email\": null, \"phone\": null, \"address\": null}, \"relationship\": \"Madre\"}";

        HttpResponse<String> response = update(staff, sosa,
                person("Marcelo", "Sosa", "DNI", documentOf(sosaPerson), today.minusYears(15), null, null, null),
                guardian);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        assertThat(personRow(sosaPerson).get("birth_date").toString()).isEqualTo(today.minusYears(45).toString());
        assertThat(countPeople()).isEqualTo(1);
        assertThat(countLinks(sosa)).isZero();
    }

    @Test
    @DisplayName("Fecha de nacimiento futura: responde VALIDATION_ERROR en person.birthDate y no la guarda")
    void fechaDeNacimientoFutura() {
        HttpResponse<String> response = update(staff, sosa,
                person("Marcelo", "Sosa", "DNI", documentOf(sosaPerson), today.plusDays(1), null, null, null), null);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(fields(response)).contains("person.birthDate");
        assertThat(personRow(sosaPerson).get("birth_date").toString()).isEqualTo(today.minusYears(45).toString());
    }

    @Test
    @DisplayName("Con responsables previos: si vuelve a ser menor y ya tiene responsables, se guarda sin pedir otro ni crear vínculos")
    void conResponsablesPrevios() {
        long father = createAdult("Carlos", "Sosa");
        link(sosa, father, "Padre", true);

        HttpResponse<String> response = update(staff, sosa,
                person("Marcelo", "Sosa", "DNI", documentOf(sosaPerson), today.minusYears(16), null, null, null),
                null);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isMinor")).isTrue();
        assertThat(countLinks(sosa)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT guardian_person_id FROM member_guardians WHERE member_id = ?",
                Long.class, sosa)).isEqualTo(father);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador recibe FORBIDDEN y nada cambia; el administrador sí puede")
    void soloSecretariaYAdministrador() {
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        String body = person("Marcelo Fabián", "Sosa", "DNI", documentOf(sosaPerson), today.minusYears(45), null,
                null, null);

        Errors.verify(update(loggedIn("contador@gmail.com"), sosa, body, null), 403, "FORBIDDEN");
        assertThat(personRow(sosaPerson)).containsEntry("first_name", "Marcelo");

        HttpResponse<String> admin = update(loggedIn("admin@gmail.com"), sosa, body, null);
        assertThat(admin.statusCode()).as(admin.body()).isEqualTo(200);
        assertThat(personRow(sosaPerson)).containsEntry("first_name", "Marcelo Fabián");
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Socio inexistente: responde 404 MEMBER_NOT_FOUND")
    void socioInexistente() {
        Errors.verify(update(staff, 9999,
                person("Marcelo", "Sosa", "DNI", "99887766", today.minusYears(45), null, null, null), null),
                404, "MEMBER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no cambia nada")
    void sinSesion() {
        Errors.verify(update(new Client(port), sosa,
                person("Marcelo Fabián", "Sosa", "DNI", documentOf(sosaPerson), today.minusYears(45), null, null,
                        null), null), 401, "UNAUTHENTICATED");
        assertThat(personRow(sosaPerson)).containsEntry("first_name", "Marcelo");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String url(long member) {
        return "/api/members/" + member;
    }

    private static HttpResponse<String> update(Client client, long member, String person, String guardian) {
        return client.put(url(member), "{\"person\": " + person + ", \"guardian\": "
                + (guardian == null ? "null" : guardian) + "}");
    }

    private static String person(String firstName, String lastName, String documentType, String documentNumber,
                                 LocalDate birthDate, String email, String phone, String address) {
        return "{\"firstName\": " + json(firstName) + ", \"lastName\": " + json(lastName)
                + ", \"documentType\": " + json(documentType) + ", \"documentNumber\": " + json(documentNumber)
                + ", \"birthDate\": " + json(birthDate == null ? null : birthDate.toString())
                + ", \"email\": " + json(email) + ", \"phone\": " + json(phone)
                + ", \"address\": " + json(address) + "}";
    }

    /** Un responsable nuevo con todos los datos que pide el alta. */
    private String guardianNew(String firstName, String lastName, String relationship) {
        int document = nextDocument++;
        return "{\"personId\": null, \"person\": " + person(firstName, lastName, "DNI", String.valueOf(document),
                today.minusYears(42), "responsable" + document + "@correo.com.ar", "2926 45-" + document % 10000,
                null) + ", \"relationship\": " + json(relationship) + "}";
    }

    private static String json(String value) {
        if (value == null) {
            return "null";
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    @SuppressWarnings("unchecked")
    private static List<String> fields(HttpResponse<String> response) {
        return (List<String>) JsonPath.read(response.body(), "$.details.fields");
    }

    private long countPeople() {
        return jdbc.queryForObject("SELECT count(*) FROM people WHERE id NOT IN (SELECT person_id FROM users "
                + "WHERE person_id IS NOT NULL)", Long.class);
    }

    private long countLinks(long member) {
        return jdbc.queryForObject("SELECT count(*) FROM member_guardians WHERE member_id = ?", Long.class, member);
    }

    private Map<String, Object> personRow(long id) {
        return jdbc.queryForMap("SELECT first_name, last_name, document_type::text AS document_type, "
                + "document_number, birth_date, email, phone, address FROM people WHERE id = ?", id);
    }

    private String documentOf(long person) {
        return jdbc.queryForObject("SELECT document_number FROM people WHERE id = ?", String.class, person);
    }

    private long memberOf(long person) {
        return jdbc.queryForObject("SELECT id FROM members WHERE person_id = ?", Long.class, person);
    }

    private long createPerson(String firstName, String lastName, LocalDate birthDate, String email, String phone) {
        return jdbc.queryForObject("INSERT INTO people (first_name, last_name, document_type, document_number, "
                + "birth_date, email, phone) VALUES (?, ?, 'DNI', ?, ?, ?, ?) RETURNING id", Long.class, firstName,
                lastName, String.valueOf(nextDocument++), Date.valueOf(birthDate), email, phone);
    }

    private long createPersonWithDocument(String firstName, String lastName, String documentNumber) {
        return jdbc.queryForObject("INSERT INTO people (first_name, last_name, document_type, document_number, "
                + "birth_date) VALUES (?, ?, 'DNI', ?, DATE '1979-08-02') RETURNING id", Long.class, firstName,
                lastName, documentNumber);
    }

    /** Un adulto de 45 años con mail y teléfono, como los que puede tener un responsable. */
    private long createAdult(String firstName, String lastName) {
        int document = nextDocument;
        return createPerson(firstName, lastName, today.minusYears(45), "persona" + document + "@correo.com.ar",
                "2926 40-" + document % 10000);
    }

    private long createMember(long person, String status) {
        LocalDate leftOn = null;
        if ("INACTIVE".equals(status)) {
            leftOn = LocalDate.of(2025, 6, 30);
        }
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on, left_on) VALUES (?, ?, ?, CAST(? AS member_status), ?, ?) RETURNING id", Long.class,
                person, nextMemberNumber++, category, status, Date.valueOf(JOINED),
                leftOn == null ? null : Date.valueOf(leftOn));
    }

    private long createMinorMember(String firstName, String lastName) {
        return createMember(createPerson(firstName, lastName, today.minusYears(12), null, null), "ACTIVE");
    }

    private long link(long member, long person, String relationship, boolean primary) {
        return jdbc.queryForObject("INSERT INTO member_guardians (member_id, guardian_person_id, relationship, "
                + "is_primary) VALUES (?, ?, ?, ?) RETURNING id", Long.class, member, person, relationship, primary);
    }
}
