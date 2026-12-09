package ar.org.centroblancoynegro.gestion.evaluacion.us26;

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
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-26 · Ver la ficha de un profesor.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los datos que la ficha muestra; las secciones, las acciones y que la
 * vista sea de solo lectura son de la pantalla y van en la lista de
 * verificación del frontend.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-26 · Ver la ficha de un profesor")
class US26VerFichaDeProfesorTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (profesores, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, third_parties RESTART IDENTITY CASCADE");
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
    }

    // ------------------------------------------------------------------
    //  Datos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Datos personales y del profesor: datos de la persona, estado, fecha de contratación y notas")
    void datosPersonalesYDelProfesor() {
        createPerson("Otra", "Persona", null, null, null, null, null, null); // corre los ids de personas
        long person = createPerson("Mariano Andrés", "Villalba", "DNI", "31442087", LocalDate.of(1985, 5, 22),
                "mariano.villalba@correo.com.ar", "351 15 618-4402", "Av. Colón 2310 — Córdoba");
        long teacher = createTeacher(person, true, LocalDate.of(2021, 3, 1), "Disponible martes y jueves.");

        HttpResponse<String> response = staff.get("/api/teachers/" + teacher);

        assertThat(response.statusCode()).isEqualTo(200);
        String body = response.body();
        assertThat(((Number) JsonPath.read(body, "$.id")).longValue()).isEqualTo(teacher);
        assertThat((Boolean) JsonPath.read(body, "$.isActive")).isTrue();
        assertThat((String) JsonPath.read(body, "$.hiredOn")).isEqualTo("2021-03-01");
        assertThat((String) JsonPath.read(body, "$.notes")).isEqualTo("Disponible martes y jueves.");
        Map<String, Object> p = JsonPath.read(body, "$.person");
        assertThat(((Number) p.get("id")).longValue()).isEqualTo(person);
        assertThat(p.get("firstName")).isEqualTo("Mariano Andrés");
        assertThat(p.get("lastName")).isEqualTo("Villalba");
        assertThat(p.get("documentType")).isEqualTo("DNI");
        assertThat(p.get("documentNumber")).isEqualTo("31442087");
        assertThat(p.get("birthDate")).isEqualTo("1985-05-22");
        assertThat(p.get("email")).isEqualTo("mariano.villalba@correo.com.ar");
        assertThat(p.get("phone")).isEqualTo("351 15 618-4402");
        assertThat(p.get("address")).isEqualTo("Av. Colón 2310 — Córdoba");
    }

    @Test
    @DisplayName("Datos personales y del profesor: sin fecha de contratación, notas ni datos de contacto, vienen vacíos")
    void datosVacios() {
        long person = createPerson("Sofía", "Mordini", null, null, null, null, null, null);
        long teacher = createTeacher(person, true, null, null);

        String body = staff.get("/api/teachers/" + teacher).body();

        assertThat((Object) JsonPath.read(body, "$.hiredOn")).isNull();
        assertThat((Object) JsonPath.read(body, "$.notes")).isNull();
        Map<String, Object> p = JsonPath.read(body, "$.person");
        assertThat(p.get("documentNumber")).isNull();
        assertThat(p.get("birthDate")).isNull();
        assertThat(p.get("email")).isNull();
        assertThat(p.get("phone")).isNull();
        assertThat(p.get("address")).isNull();
    }

    @Test
    @DisplayName("Datos personales y del profesor: un profesor inactivo se puede ver y viene marcado como inactivo")
    void profesorInactivo() {
        long teacher = createTeacher(createPerson("Sergio Daniel", "Nieto", null, null, null, null, null, null),
                false, LocalDate.of(2018, 3, 15), null);

        HttpResponse<String> response = staff.get("/api/teachers/" + teacher);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isFalse();
    }

    // ------------------------------------------------------------------
    //  Acciones (lo que necesita del servidor)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Acciones sobre el profesor: trae el tercero de la misma persona, para precargarlo en el pago de sueldo")
    void terceroVinculado() {
        long villalba = createPerson("Mariano", "Villalba", null, null, null, null, null, null);
        long otra = createPerson("Lucía", "Ferrer", null, null, null, null, null, null);
        createThirdParty("Ferrer Lucía", otra, true); // tercero de otra persona: no tiene que aparecer
        long thirdParty = createThirdParty("Villalba Mariano Andrés", villalba, true);
        long teacher = createTeacher(villalba, true, null, null);

        Map<String, Object> tp = JsonPath.read(staff.get("/api/teachers/" + teacher).body(), "$.thirdParty");

        assertThat(((Number) tp.get("id")).longValue()).isEqualTo(thirdParty);
        assertThat(tp.get("legalName")).isEqualTo("Villalba Mariano Andrés");
        assertThat(tp.get("isActive")).isEqualTo(true);
    }

    @Test
    @DisplayName("Acciones sobre el profesor: si no es tercero viene vacío, y si el tercero está desactivado viene marcado")
    void sinTerceroOTerceroInactivo() {
        long sinTercero = createTeacher(createPerson("Sofía", "Mordini", null, null, null, null, null, null),
                true, null, null);
        long person = createPerson("Hernán", "Costa", null, null, null, null, null, null);
        createThirdParty("Costa Hernán", person, false);
        long conTerceroInactivo = createTeacher(person, true, null, null);

        String sin = staff.get("/api/teachers/" + sinTercero).body();
        String inactivo = staff.get("/api/teachers/" + conTerceroInactivo).body();

        assertThat((Object) JsonPath.read(sin, "$.thirdParty")).isNull();
        assertThat((Boolean) JsonPath.read(inactivo, "$.thirdParty.isActive")).isFalse();
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede ver la ficha, el administrador sí")
    void soloSecretariaYAdministrador() {
        long teacher = createTeacher(createPerson("Lucía", "Ferrer", null, null, null, null, null, null),
                true, null, null);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").get("/api/teachers/" + teacher), 403, "FORBIDDEN");
        HttpResponse<String> admin = loggedIn("admin@gmail.com").get("/api/teachers/" + teacher);
        assertThat(admin.statusCode()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(admin.body(), "$.id")).longValue()).isEqualTo(teacher);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Profesor inexistente: responde 404 TEACHER_NOT_FOUND, también con el id de una persona que no es profesor")
    void profesorInexistente() {
        long person = createPerson("Otra", "Persona", null, null, null, null, null, null);

        Errors.verify(staff.get("/api/teachers/9999"), 404, "TEACHER_NOT_FOUND");
        Errors.verify(staff.get("/api/teachers/" + person), 404, "TEACHER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: la ficha responde 401 UNAUTHENTICATED")
    void sinSesion() {
        long teacher = createTeacher(createPerson("Lucía", "Ferrer", null, null, null, null, null, null),
                true, null, null);

        Errors.verify(new Client(port).get("/api/teachers/" + teacher), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private long createPerson(String firstName, String lastName, String documentType, String documentNumber,
            LocalDate birthDate, String email, String phone, String address) {
        return jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, document_type, document_number, birth_date, email, "
                        + "phone, address) VALUES (?, ?, CAST(? AS document_type), ?, ?, ?, ?, ?) RETURNING id",
                Long.class, firstName, lastName, documentType, documentNumber,
                birthDate == null ? null : Date.valueOf(birthDate), email, phone, address);
    }

    private long createTeacher(long personId, boolean active, LocalDate hiredOn, String notes) {
        return jdbc.queryForObject(
                "INSERT INTO teachers (person_id, is_active, hired_on, notes) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, personId, active, hiredOn == null ? null : Date.valueOf(hiredOn), notes);
    }

    private long createThirdParty(String legalName, long personId, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO third_parties (legal_name, person_id, is_active) VALUES (?, ?, ?) RETURNING id",
                Long.class, legalName, personId, active);
    }
}
