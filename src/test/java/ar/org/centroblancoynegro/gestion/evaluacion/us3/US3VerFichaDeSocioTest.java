package ar.org.centroblancoynegro.gestion.evaluacion.us3;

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
 * Tests ocultos de la US-3 · Ver la ficha de un socio.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los datos que la ficha muestra; las secciones, las acciones y que la
 * vista sea de solo lectura son de la pantalla y van en la lista de
 * verificación del frontend.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-3 · Ver la ficha de un socio")
class US3VerFichaDeSocioTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    long activeCategory;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (socios, grupos familiares, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, family_groups "
                + "RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        activeCategory = createCategory("Activo mayor", true);
    }

    @Test
    @DisplayName("Datos personales y de socio: datos de la persona, número, categoría, estado y fecha de alta")
    void datosPersonalesYDeSocio() {
        long person = createPerson("Marcelo Fabián", "Sosa", "DNI", "24905771", LocalDate.of(1975, 8, 12),
                "marcelo.sosa@correo.com.ar", "351 415-2280", "Belgrano 1447 — Córdoba");
        long member = createMember(person, 1156, activeCategory, LocalDate.of(2016, 4, 3), null, null);

        HttpResponse<String> response = staff.get("/api/members/" + member);

        assertThat(response.statusCode()).isEqualTo(200);
        String body = response.body();
        assertThat(((Number) JsonPath.read(body, "$.id")).longValue()).isEqualTo(member);
        assertThat(((Number) JsonPath.read(body, "$.memberNumber")).intValue()).isEqualTo(1156);
        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("ACTIVE");
        assertThat((String) JsonPath.read(body, "$.joinedOn")).isEqualTo("2016-04-03");
        assertThat((Object) JsonPath.read(body, "$.leftOn")).isNull();
        assertThat(((Number) JsonPath.read(body, "$.person.id")).longValue()).isEqualTo(person);
        assertThat((String) JsonPath.read(body, "$.person.firstName")).isEqualTo("Marcelo Fabián");
        assertThat((String) JsonPath.read(body, "$.person.lastName")).isEqualTo("Sosa");
        assertThat((String) JsonPath.read(body, "$.person.documentType")).isEqualTo("DNI");
        assertThat((String) JsonPath.read(body, "$.person.documentNumber")).isEqualTo("24905771");
        assertThat((String) JsonPath.read(body, "$.person.birthDate")).isEqualTo("1975-08-12");
        assertThat((String) JsonPath.read(body, "$.person.email")).isEqualTo("marcelo.sosa@correo.com.ar");
        assertThat((String) JsonPath.read(body, "$.person.phone")).isEqualTo("351 415-2280");
        assertThat((String) JsonPath.read(body, "$.person.address")).isEqualTo("Belgrano 1447 — Córdoba");
        assertThat(((Number) JsonPath.read(body, "$.category.id")).longValue()).isEqualTo(activeCategory);
        assertThat((String) JsonPath.read(body, "$.category.name")).isEqualTo("Activo mayor");
        assertThat((Boolean) JsonPath.read(body, "$.category.isActive")).isTrue();
    }

    @Test
    @DisplayName("Datos personales y de socio: los datos de contacto que no tiene vienen vacíos")
    void datosDeContactoVacios() {
        long person = createPerson("Julieta", "Sosa", "DNI", "45111222", LocalDate.of(2001, 5, 2),
                null, null, null);
        long member = createMember(person, 1290, activeCategory, LocalDate.of(2020, 1, 1), null, null);

        String body = staff.get("/api/members/" + member).body();

        assertThat((Object) JsonPath.read(body, "$.person.email")).isNull();
        assertThat((Object) JsonPath.read(body, "$.person.phone")).isNull();
        assertThat((Object) JsonPath.read(body, "$.person.address")).isNull();
    }

    @Test
    @DisplayName("Socio dado de baja: viene inactivo y con su fecha de baja")
    void socioDadoDeBaja() {
        long person = createPerson("Héctor Raúl", "Gauna", "DNI", "14552019", LocalDate.of(1960, 3, 1),
                null, null, null);
        long member = createMember(person, 412, activeCategory, LocalDate.of(2010, 3, 1),
                LocalDate.of(2026, 6, 30), null);

        String body = staff.get("/api/members/" + member).body();

        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("INACTIVE");
        assertThat((String) JsonPath.read(body, "$.leftOn")).isEqualTo("2026-06-30");
    }

    @Test
    @DisplayName("Categoría desactivada: viene con su nombre y marcada como no vigente")
    void categoriaDesactivada() {
        long oldCategory = createCategory("Activo mayor (vieja)", false);
        long person = createPerson("Marcelo", "Sosa", "DNI", "24905771", LocalDate.of(1975, 8, 12), null, null, null);
        long member = createMember(person, 1156, oldCategory, LocalDate.of(2016, 4, 3), null, null);

        String body = staff.get("/api/members/" + member).body();

        assertThat(((Number) JsonPath.read(body, "$.category.id")).longValue()).isEqualTo(oldCategory);
        assertThat((String) JsonPath.read(body, "$.category.name")).isEqualTo("Activo mayor (vieja)");
        assertThat((Boolean) JsonPath.read(body, "$.category.isActive")).isFalse();
    }

    @Test
    @DisplayName("Socio sin grupo familiar: el grupo familiar viene vacío")
    void socioSinGrupoFamiliar() {
        long person = createPerson("Marcelo", "Sosa", "DNI", "24905771", LocalDate.of(1975, 8, 12), null, null, null);
        long member = createMember(person, 1156, activeCategory, LocalDate.of(2016, 4, 3), null, null);

        String body = staff.get("/api/members/" + member).body();

        assertThat((Object) JsonPath.read(body, "$.familyGroup")).isNull();
    }

    @Test
    @DisplayName("Grupo familiar: el grupo y los otros socios, activos e inactivos, por apellido y nombre")
    void grupoFamiliar() {
        long group = jdbc.queryForObject(
                "INSERT INTO family_groups (name) VALUES ('Familia Sosa Bianchi') RETURNING id", Long.class);
        long rodrigo = createMember(createPerson("Rodrigo Emanuel", "Sosa Bianchi", "DNI", "48312905",
                LocalDate.of(2011, 11, 27), null, null, null), 1078, activeCategory, LocalDate.of(2022, 2, 19), null, group);
        long lucia = createMember(createPerson("Lucía Belén", "Sosa Bianchi", "DNI", "46870112",
                LocalDate.of(2006, 1, 9), null, null, null), 1079, activeCategory, LocalDate.of(2022, 2, 19), null, group);
        long hector = createMember(createPerson("Héctor Raúl", "Bianchi", "DNI", "11204578",
                LocalDate.of(1955, 6, 1), null, null, null), 612, activeCategory, LocalDate.of(2000, 1, 1),
                LocalDate.of(2025, 12, 31), group);
        long ana = createMember(createPerson("Ana", "Sosa Bianchi", null, null,
                LocalDate.of(2015, 4, 4), null, null, null), 1080, activeCategory, LocalDate.of(2023, 3, 1), null, group);
        // De otro grupo: no tiene que aparecer.
        long other = jdbc.queryForObject("INSERT INTO family_groups (name) VALUES ('Familia Ruiz') RETURNING id",
                Long.class);
        createMember(createPerson("Vanina", "Ruiz", "DNI", "30111222", LocalDate.of(1983, 1, 1), null, null, null),
                2001, activeCategory, LocalDate.of(2019, 1, 1), null, other);

        String body = staff.get("/api/members/" + rodrigo).body();

        assertThat(((Number) JsonPath.read(body, "$.familyGroup.id")).longValue()).isEqualTo(group);
        assertThat((String) JsonPath.read(body, "$.familyGroup.name")).isEqualTo("Familia Sosa Bianchi");
        List<Map<String, Object>> members = JsonPath.read(body, "$.familyGroup.members");
        assertThat(members).extracting(m -> ((Number) m.get("id")).longValue()).containsExactly(hector, ana, lucia);
        Map<String, Object> h = members.get(0);
        assertThat(((Number) h.get("memberNumber")).intValue()).isEqualTo(612);
        assertThat(h.get("firstName")).isEqualTo("Héctor Raúl");
        assertThat(h.get("lastName")).isEqualTo("Bianchi");
        assertThat(h.get("documentNumber")).isEqualTo("11204578");
        assertThat(h.get("status")).isEqualTo("INACTIVE");
        assertThat(members.get(1).get("documentNumber")).isNull();
        assertThat(members.get(2).get("status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("Secciones disponibles: el servidor indica si el socio es menor (para mostrar Responsables)")
    void esMenor() {
        long minor = createMember(createPerson("Rodrigo", "Sosa", "DNI", "48312905", today.minusYears(14), null, null, null),
                1078, activeCategory, LocalDate.of(2022, 2, 19), null, null);
        long adult = createMember(createPerson("Marcelo", "Sosa", "DNI", "24905771", today.minusYears(51), null, null, null),
                1156, activeCategory, LocalDate.of(2016, 4, 3), null, null);
        long eighteenToday = createMember(createPerson("Lucía", "Sosa", "DNI", "46870112", today.minusYears(18),
                null, null, null), 1079, activeCategory, LocalDate.of(2022, 2, 19), null, null);
        long eighteenTomorrow = createMember(createPerson("Tomás", "Sosa", "DNI", "46870113",
                today.minusYears(18).plusDays(1), null, null, null), 1081, activeCategory, LocalDate.of(2022, 2, 19), null, null);

        assertThat((Boolean) JsonPath.read(staff.get("/api/members/" + minor).body(), "$.isMinor")).isTrue();
        assertThat((Boolean) JsonPath.read(staff.get("/api/members/" + adult).body(), "$.isMinor")).isFalse();
        assertThat((Boolean) JsonPath.read(staff.get("/api/members/" + eighteenToday).body(), "$.isMinor"))
                .as("cumple 18 hoy: ya es mayor").isFalse();
        assertThat((Boolean) JsonPath.read(staff.get("/api/members/" + eighteenTomorrow).body(), "$.isMinor"))
                .as("cumple 18 mañana: todavía es menor").isTrue();
    }

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede ver la ficha, el administrador sí")
    void soloSecretariaYAdministrador() {
        long member = createMember(createPerson("Marcelo", "Sosa", "DNI", "24905771", LocalDate.of(1975, 8, 12),
                null, null, null), 1156, activeCategory, LocalDate.of(2016, 4, 3), null, null);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").get("/api/members/" + member), 403, "FORBIDDEN");
        HttpResponse<String> admin = loggedIn("admin@gmail.com").get("/api/members/" + member);
        assertThat(admin.statusCode()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(admin.body(), "$.memberNumber")).intValue()).isEqualTo(1156);
    }

    @Test
    @DisplayName("Socio inexistente: responde 404 MEMBER_NOT_FOUND")
    void socioInexistente() {
        Errors.verify(staff.get("/api/members/9999"), 404, "MEMBER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: la ficha responde 401 UNAUTHENTICATED")
    void sinSesion() {
        long member = createMember(createPerson("Marcelo", "Sosa", "DNI", "24905771", LocalDate.of(1975, 8, 12),
                null, null, null), 1156, activeCategory, LocalDate.of(2016, 4, 3), null, null);

        Errors.verify(new Client(port).get("/api/members/" + member), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private long createCategory(String name, boolean active) {
        return jdbc.queryForObject("INSERT INTO member_categories (name, is_active) VALUES (?, ?) RETURNING id",
                Long.class, name, active);
    }

    private long createPerson(String firstName, String lastName, String documentType, String documentNumber,
            LocalDate birthDate, String email, String phone, String address) {
        return jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, document_type, document_number, birth_date, email, "
                        + "phone, address) VALUES (?, ?, CAST(? AS document_type), ?, ?, ?, ?, ?) RETURNING id",
                Long.class, firstName, lastName, documentType, documentNumber,
                birthDate == null ? null : java.sql.Date.valueOf(birthDate), email, phone, address);
    }

    /** Con {@code leftOn} no nulo, el socio queda dado de baja. */
    private long createMember(long personId, int number, long categoryId, LocalDate joinedOn, LocalDate leftOn,
            Long familyGroupId) {
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on, left_on, "
                        + "family_group_id) VALUES (?, ?, ?, CAST(? AS member_status), ?, ?, ?) RETURNING id",
                Long.class, personId, number, categoryId, leftOn == null ? "ACTIVE" : "INACTIVE",
                java.sql.Date.valueOf(joinedOn), leftOn == null ? null : java.sql.Date.valueOf(leftOn), familyGroupId);
    }
}
