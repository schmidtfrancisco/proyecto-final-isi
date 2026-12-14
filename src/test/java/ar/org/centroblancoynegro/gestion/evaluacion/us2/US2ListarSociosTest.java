package ar.org.centroblancoynegro.gestion.evaluacion.us2;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.net.http.HttpResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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
 * Tests ocultos de la US-2 · Buscar y listar socios con filtros.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * "Ir a la ficha" y "Acciones disponibles en pantalla" son de la pantalla y
 * van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-2 · Buscar y listar socios con filtros")
class US2ListarSociosTest {

    private static final String URL = "/api/members";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long activoMayor;

    long cadete;

    long vitalicio;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (socios, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories RESTART IDENTITY CASCADE");
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        activoMayor = createCategory("Activo mayor", true);
        cadete = createCategory("Cadete", true);
        vitalicio = createCategory("Vitalicio", false);
    }

    // ------------------------------------------------------------------
    //  Listado y orden
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Datos de los socios: número, apellido y nombre, documento, categoría y estado")
    void datosDeLosSocios() {
        createPerson("Otra", "Persona", "99999999"); // corre los ids de personas para que no coincidan con los de socios
        long member = createMember(1042, "María Elena", "Gauna", "17482309", vitalicio, "ACTIVE");

        HttpResponse<String> response = staff.get(URL);

        assertThat(response.statusCode()).isEqualTo(200);
        List<Map<String, Object>> items = JsonPath.read(response.body(), "$.items");
        assertThat(items).hasSize(1);
        Map<String, Object> m = items.get(0);
        assertThat(((Number) m.get("id")).longValue()).isEqualTo(member);
        assertThat(((Number) m.get("memberNumber")).intValue()).isEqualTo(1042);
        assertThat(m.get("firstName")).isEqualTo("María Elena");
        assertThat(m.get("lastName")).isEqualTo("Gauna");
        assertThat(m.get("documentType")).isEqualTo("DNI");
        assertThat(m.get("documentNumber")).isEqualTo("17482309");
        assertThat(m.get("status")).isEqualTo("ACTIVE");
        Map<String, Object> category = (Map<String, Object>) m.get("category");
        assertThat(((Number) category.get("id")).longValue()).isEqualTo(vitalicio);
        assertThat(category.get("name")).isEqualTo("Vitalicio");
        assertThat(category.get("isActive")).isEqualTo(false);
    }

    @Test
    @DisplayName("Orden por defecto: por apellido y, a igual apellido, por nombre")
    void ordenPorDefecto() {
        createMember(1001, "Vanina", "Ruiz", "30000001", activoMayor, "ACTIVE");
        createMember(1002, "Lucía", "Ferrer", "30000002", activoMayor, "ACTIVE");
        createMember(1003, "Ana", "Ruiz", "30000003", activoMayor, "ACTIVE");
        createMember(1004, "Hernán", "Costa", "30000004", activoMayor, "ACTIVE");

        String body = staff.get(URL).body();

        assertThat((List<String>) JsonPath.read(body, "$.items[*].lastName"))
                .containsExactly("Costa", "Ferrer", "Ruiz", "Ruiz");
        assertThat((List<String>) JsonPath.read(body, "$.items[*].firstName"))
                .containsExactly("Hernán", "Lucía", "Ana", "Vanina");
    }

    @Test
    @DisplayName("Orden seleccionable: por número, documento, categoría y estado, ascendente o descendente")
    void ordenSeleccionable() {
        createMember(1200, "Lucía", "Ferrer", "20000003", cadete, "ACTIVE");
        createMember(1100, "Hernán", "Costa", "20000001", activoMayor, "INACTIVE");
        createMember(1300, "Ana", "Ruiz", "20000002", vitalicio, "ACTIVE");

        assertThat(numbers(URL + "?status=ALL&sort=memberNumber&direction=desc")).containsExactly(1300, 1200, 1100);
        assertThat(numbers(URL + "?status=ALL&sort=memberNumber&direction=asc")).containsExactly(1100, 1200, 1300);
        assertThat(numbers(URL + "?status=ALL&sort=documentNumber")).containsExactly(1100, 1300, 1200);
        assertThat(numbers(URL + "?status=ALL&sort=category&direction=asc")).containsExactly(1100, 1200, 1300);
        assertThat(numbers(URL + "?status=ALL&sort=name&direction=desc")).containsExactly(1300, 1200, 1100);
        List<Integer> byStatus = numbers(URL + "?status=ALL&sort=status&direction=desc");
        assertThat(byStatus.get(0)).isEqualTo(1100); // descendente: INACTIVE antes que ACTIVE
    }

    @Test
    @DisplayName("Orden seleccionable: se ordena todo el padrón, no solo la página")
    void ordenSobreTodoElPadron() {
        for (int i = 1; i <= 30; i++) {
            createMember(2000 + i, "Socio", "Apellido " + (char) ('A' + (i % 26)) + i, "4000" + (1000 + i), activoMayor,
                    "ACTIVE");
        }

        String body = staff.get(URL + "?sort=memberNumber&direction=desc&page=0&size=25").body();

        assertThat((List<Integer>) JsonPath.read(body, "$.items[*].memberNumber")).startsWith(2030, 2029);
        assertThat((List<Integer>) JsonPath.read(staff.get(URL + "?sort=memberNumber&direction=desc&page=1&size=25")
                .body(), "$.items[*].memberNumber")).containsExactly(2005, 2004, 2003, 2002, 2001);
    }

    // ------------------------------------------------------------------
    //  Búsqueda
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Búsqueda por texto: parte del nombre o del apellido, o apellido y nombre juntos")
    void busquedaPorTexto() {
        createMember(1042, "María Elena", "Gauna", "17482309", activoMayor, "ACTIVE");
        createMember(1078, "Rodrigo Emanuel", "Sosa Bianchi", "48312905", cadete, "ACTIVE");
        createMember(1093, "Juan Ignacio", "Peralta", "28904117", activoMayor, "ACTIVE");

        assertThat(numbers(URL + "?search=gaun")).containsExactly(1042);
        assertThat(numbers(URL + "?search=elena")).containsExactly(1042);
        assertThat(numbers(URL + "?search=" + encode("Gauna María"))).containsExactly(1042);
        assertThat(numbers(URL + "?search=bianchi")).containsExactly(1078);
        assertThat(numbers(URL + "?search=" + encode("Sosa Bianchi Rodrigo"))).containsExactly(1078);
    }

    @Test
    @DisplayName("Búsqueda por documento: el documento completo, con o sin puntos; una parte no alcanza")
    void busquedaPorDocumento() {
        createMember(1042, "María Elena", "Gauna", "17482309", activoMayor, "ACTIVE");
        createMember(1093, "Juan Ignacio", "Peralta", "28904117", activoMayor, "ACTIVE");

        assertThat(numbers(URL + "?search=17482309")).containsExactly(1042);
        assertThat(numbers(URL + "?search=17.482.309")).containsExactly(1042);
        assertThat(numbers(URL + "?search=174823")).isEmpty();
    }

    @Test
    @DisplayName("Búsqueda por número de socio: trae ese socio y también al que tenga ese número como documento")
    void busquedaPorNumeroDeSocio() {
        createMember(1042, "María Elena", "Gauna", "17482309", activoMayor, "ACTIVE");
        createMember(5001, "Pedro", "Lobos", "1042", activoMayor, "ACTIVE");
        createMember(1043, "Juan Ignacio", "Peralta", "28904117", activoMayor, "ACTIVE");

        assertThat(numbers(URL + "?search=1042")).containsExactlyInAnyOrder(1042, 5001);
        assertThat(numbers(URL + "?search=104")).isEmpty();
    }

    @Test
    @DisplayName("Indiferente a mayúsculas y acentos: «perez» encuentra «Pérez», y al revés")
    void indiferenteAMayusculasYAcentos() {
        createMember(1001, "Juan", "Pérez", "30000001", activoMayor, "ACTIVE");
        createMember(1002, "Ana", "PEREZ", "30000002", activoMayor, "ACTIVE");
        createMember(1003, "Mónica", "Núñez", "30000003", activoMayor, "ACTIVE");
        createMember(1004, "Lucía", "Ferrer", "30000004", activoMayor, "ACTIVE");

        assertThat(numbers(URL + "?search=perez")).containsExactlyInAnyOrder(1001, 1002);
        assertThat(numbers(URL + "?search=" + encode("PÉREZ"))).containsExactlyInAnyOrder(1001, 1002);
        assertThat(numbers(URL + "?search=nunez")).containsExactly(1003);
        assertThat(numbers(URL + "?search=monica")).containsExactly(1003);
    }

    // ------------------------------------------------------------------
    //  Filtros
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Activos por defecto: sin tocar nada, solo los socios activos")
    void activosPorDefecto() {
        createMember(1001, "Juan", "Pérez", "30000001", activoMayor, "ACTIVE");
        createMember(1002, "Carla", "Villalba", "30000002", cadete, "INACTIVE");

        assertThat(numbers(URL)).containsExactly(1001);
    }

    @Test
    @DisplayName("Filtro por estado: solo los del estado elegido; con ALL, todos")
    void filtroPorEstado() {
        createMember(1001, "Juan", "Pérez", "30000001", activoMayor, "ACTIVE");
        createMember(1002, "Carla", "Villalba", "30000002", cadete, "INACTIVE");
        createMember(1003, "Rosa", "Medina", "30000003", vitalicio, "INACTIVE");

        assertThat(numbers(URL + "?status=INACTIVE")).containsExactly(1003, 1002);
        assertThat(numbers(URL + "?status=ACTIVE")).containsExactly(1001);
        assertThat(numbers(URL + "?status=ALL")).containsExactly(1003, 1001, 1002);
    }

    @Test
    @DisplayName("Filtro por categoría: solo los de la categoría elegida; una que no existe responde VALIDATION_ERROR")
    void filtroPorCategoria() {
        createMember(1001, "Juan", "Pérez", "30000001", activoMayor, "ACTIVE");
        createMember(1002, "Rodrigo", "Sosa", "30000002", cadete, "ACTIVE");
        createMember(1003, "Alicia", "Ferreyra", "30000003", vitalicio, "ACTIVE");

        assertThat(numbers(URL + "?categoryId=" + cadete)).containsExactly(1002);
        assertThat(numbers(URL + "?categoryId=" + vitalicio)).containsExactly(1003);
        HttpResponse<String> missing = staff.get(URL + "?categoryId=9999");
        Errors.verify(missing, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(missing.body(), "$.details.fields")).contains("categoryId");
    }

    @Test
    @DisplayName("Filtros combinados: categoría, estado y búsqueda a la vez")
    void filtrosCombinados() {
        createMember(1001, "Juan", "Pérez", "30000001", cadete, "ACTIVE");
        createMember(1002, "Carla", "Pérez", "30000002", cadete, "INACTIVE");
        createMember(1003, "Rosa", "Pérez", "30000003", activoMayor, "INACTIVE");
        createMember(1004, "Ana", "Ruiz", "30000004", cadete, "INACTIVE");

        assertThat(numbers(URL + "?status=INACTIVE&categoryId=" + cadete)).containsExactly(1002, 1004);
        assertThat(numbers(URL + "?status=INACTIVE&categoryId=" + cadete + "&search=perez")).containsExactly(1002);
    }

    @Test
    @DisplayName("Sin resultados: responde 200 con la lista vacía y total 0")
    void sinResultados() {
        createMember(1001, "Juan", "Pérez", "30000001", activoMayor, "ACTIVE");

        HttpResponse<String> response = staff.get(URL + "?search=peralt");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(response.body(), "$.items")).isEmpty();
        assertThat(((Number) JsonPath.read(response.body(), "$.total")).longValue()).isZero();
    }

    // ------------------------------------------------------------------
    //  Paginado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Paginado: 25 por página por defecto, 50 o 100 a elección, y el total de los que coinciden")
    void paginado() {
        for (int i = 1; i <= 30; i++) {
            createMember(2000 + i, "Socio", String.format("Apellido %02d", i), "4000" + (1000 + i), activoMayor,
                    "ACTIVE");
        }
        createMember(3000, "Dado", "De Baja", "50000000", activoMayor, "INACTIVE");

        String first = staff.get(URL).body();
        assertThat((List<Object>) JsonPath.read(first, "$.items")).hasSize(25);
        assertThat(((Number) JsonPath.read(first, "$.page")).intValue()).isZero();
        assertThat(((Number) JsonPath.read(first, "$.size")).intValue()).isEqualTo(25);
        assertThat(((Number) JsonPath.read(first, "$.total")).longValue()).isEqualTo(30);

        String second = staff.get(URL + "?page=1").body();
        assertThat((List<Integer>) JsonPath.read(second, "$.items[*].memberNumber"))
                .containsExactly(2026, 2027, 2028, 2029, 2030);

        assertThat((List<Object>) JsonPath.read(staff.get(URL + "?size=50").body(), "$.items")).hasSize(30);
        assertThat((List<Object>) JsonPath.read(staff.get(URL + "?size=100&status=ALL").body(), "$.items"))
                .hasSize(31);
        assertThat(((Number) JsonPath.read(staff.get(URL + "?status=ALL").body(), "$.total"))
                .longValue()).isEqualTo(31);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede ver el listado, el administrador sí")
    void soloSecretariaYAdministrador() {
        createMember(1001, "Juan", "Pérez", "30000001", activoMayor, "ACTIVE");
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").get(URL), 403, "FORBIDDEN");
        HttpResponse<String> admin = loggedIn("admin@gmail.com").get(URL);
        assertThat(admin.statusCode()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(admin.body(), "$.items")).hasSize(1);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Parámetros inválidos: un estado, un orden o un tamaño de página que no existen responden VALIDATION_ERROR")
    void parametrosInvalidos() {
        HttpResponse<String> status = staff.get(URL + "?status=SUSPENDED");
        Errors.verify(status, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(status.body(), "$.details.fields")).contains("status");

        HttpResponse<String> sort = staff.get(URL + "?sort=email");
        Errors.verify(sort, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(sort.body(), "$.details.fields")).contains("sort");

        HttpResponse<String> size = staff.get(URL + "?size=10");
        Errors.verify(size, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(size.body(), "$.details.fields")).contains("size");
    }

    @Test
    @DisplayName("Sin sesión: el listado responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private List<Integer> numbers(String url) {
        HttpResponse<String> response = staff.get(url);
        assertThat(response.statusCode()).as("GET %s", url).isEqualTo(200);
        return JsonPath.read(response.body(), "$.items[*].memberNumber");
    }

    private long createCategory(String name, boolean active) {
        return jdbc.queryForObject("INSERT INTO member_categories (name, is_active) VALUES (?, ?) RETURNING id",
                Long.class, name, active);
    }

    private long createPerson(String firstName, String lastName, String documentNumber) {
        return jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, document_type, document_number, birth_date) "
                        + "VALUES (?, ?, 'DNI', ?, DATE '1980-01-01') RETURNING id",
                Long.class, firstName, lastName, documentNumber);
    }

    private long createMember(int memberNumber, String firstName, String lastName, String documentNumber,
            long categoryId, String status) {
        long person = createPerson(firstName, lastName, documentNumber);
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on, left_on) "
                        + "VALUES (?, ?, ?, CAST(? AS member_status), DATE '2016-04-03', "
                        + "CASE WHEN ? = 'INACTIVE' THEN DATE '2025-06-30' END) RETURNING id",
                Long.class, person, memberNumber, categoryId, status, status);
    }
}
