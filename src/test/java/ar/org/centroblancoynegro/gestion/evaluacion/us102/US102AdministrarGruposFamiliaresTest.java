package ar.org.centroblancoynegro.gestion.evaluacion.us102;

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
 * Tests ocultos de la US-102 · Administrar grupos familiares.
 *
 * Son de caja negra: grupos y socios se cargan con SQL directo, las acciones se
 * piden por HTTP y después se mira la base.
 *
 * Datos base: el grupo «Familia Sosa Bianchi» con Lucía (N° 1079, activa) y
 * Rodrigo (N° 1078, activo, sin DNI); el grupo «Familia Gómez» con Valentina
 * (N° 1533, activa); el socio Martín Ferreyra (N° 1388, activo, sin grupo) y el
 * socio Héctor Bianchi (N° 612, dado de baja, sin grupo).
 *
 * El aviso de que el socio sale del grupo anterior, la marca de sin documento,
 * la distinción visual de los dados de baja, el menú y las acciones de la ficha
 * van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-102 · Administrar grupos familiares")
class US102AdministrarGruposFamiliaresTest {

    private static final String URL = "/api/family-groups";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long category;

    long sosaBianchi;

    long gomezGroup;

    long lucia;

    long rodrigo;

    long valentina;

    long ferreyra;

    long bianchi;

    @BeforeEach
    void setUpDatabase() {
        jdbc.execute("TRUNCATE user_roles, users, people, members, member_categories, family_groups, "
                + "member_status_changes RESTART IDENTITY CASCADE");
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");

        category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active) VALUES ('Activo', true) "
                + "RETURNING id", Long.class);
        sosaBianchi = group("Familia Sosa Bianchi", true);
        gomezGroup = group("Familia Gómez", true);
        lucia = member("Lucía Belén", "Sosa Bianchi", 1079, "46870112", true, sosaBianchi);
        rodrigo = member("Rodrigo Emanuel", "Sosa Bianchi", 1078, null, true, sosaBianchi);
        valentina = member("Valentina", "Gómez", 1533, "47221390", true, gomezGroup);
        ferreyra = member("Martín Ezequiel", "Ferreyra", 1388, "38455201", true, null);
        bianchi = member("Héctor Raúl", "Bianchi", 612, "11204578", false, null);
    }

    // ------------------------------------------------------------------
    //  Alta y nombre
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Crear un grupo: queda creado, activo y vacío; responde 201 con el detalle")
    void crearUnGrupo() {
        HttpResponse<String> response = create(staff, "Familia Medina", null);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        long id = id(response);
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Familia Medina");
        assertThat((Boolean) JsonPath.read(response.body(), "$.active")).isTrue();
        assertThat(memberIds(response)).isEmpty();
        Map<String, Object> row = jdbc.queryForMap("SELECT name, is_active FROM family_groups WHERE id = ?", id);
        assertThat(row).containsEntry("name", "Familia Medina").containsEntry("is_active", true);
    }

    @Test
    @DisplayName("Nombre obligatorio: vacío, en blanco o de más de 80 caracteres responde VALIDATION_ERROR en name, al crear y al renombrar")
    void nombreObligatorio() {
        for (String name : new String[] {null, "", "   ", "a".repeat(81)}) {
            HttpResponse<String> created = create(staff, name, null);
            Errors.verify(created, 400, "VALIDATION_ERROR");
            assertThat(fields(created)).as("alta: " + name).contains("name");
            HttpResponse<String> renamed = rename(staff, gomezGroup, name);
            Errors.verify(renamed, 400, "VALIDATION_ERROR");
            assertThat(fields(renamed)).as("renombrar: " + name).contains("name");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM family_groups", Integer.class)).isEqualTo(2);
        assertThat(groupName(gomezGroup)).isEqualTo("Familia Gómez");

        assertThat(create(staff, "a".repeat(80), null).statusCode()).isEqualTo(201);
        assertThat(rename(staff, gomezGroup, "b".repeat(80)).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("Nombre repetido: se crea otro grupo con el mismo nombre")
    void nombreRepetido() {
        HttpResponse<String> response = create(staff, "Familia Gómez", null);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(id(response)).isNotEqualTo(gomezGroup);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM family_groups WHERE name = 'Familia Gómez'",
                Integer.class)).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    //  Integrantes
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Agregar socios: queda en el grupo, figura en el detalle y su ficha muestra el grupo")
    void agregarSocios() {
        HttpResponse<String> response = add(staff, gomezGroup, ferreyra);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(memberIds(response)).containsExactlyInAnyOrder(valentina, ferreyra);
        assertThat(groupOf(ferreyra)).isEqualTo(gomezGroup);
        HttpResponse<String> profile = staff.get("/api/members/" + ferreyra);
        assertThat(((Number) JsonPath.read(profile.body(), "$.familyGroup.id")).longValue()).isEqualTo(gomezGroup);
        assertThat((String) JsonPath.read(profile.body(), "$.familyGroup.name")).isEqualTo("Familia Gómez");
    }

    @Test
    @DisplayName("Agregar socios: agregar a quien ya es integrante responde MEMBER_ALREADY_IN_GROUP")
    void yaEsIntegrante() {
        Errors.verify(add(staff, sosaBianchi, lucia), 409, "MEMBER_ALREADY_IN_GROUP");
        assertThat(groupOf(lucia)).isEqualTo(sosaBianchi);
    }

    @Test
    @DisplayName("Socio en otro grupo: pasa al grupo nuevo y deja de figurar en el anterior")
    void socioEnOtroGrupo() {
        HttpResponse<String> response = add(staff, gomezGroup, lucia);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(memberIds(response)).contains(lucia);
        assertThat(groupOf(lucia)).isEqualTo(gomezGroup);
        assertThat(memberIds(staff.get(URL + "/" + sosaBianchi))).containsExactly(rodrigo);
    }

    @Test
    @DisplayName("Sacar un socio: queda sin grupo y el resto de sus datos no cambia")
    void sacarUnSocio() {
        Map<String, Object> before = memberRow(lucia);

        HttpResponse<String> response = remove(staff, sosaBianchi, lucia);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(memberIds(response)).containsExactly(rodrigo);
        assertThat(groupOf(lucia)).isNull();
        assertThat(memberRow(lucia)).isEqualTo(before);
    }

    @Test
    @DisplayName("Sacar un socio: si no está en ese grupo responde MEMBER_NOT_IN_GROUP y no cambia nada")
    void noEstaEnElGrupo() {
        Errors.verify(remove(staff, sosaBianchi, valentina), 404, "MEMBER_NOT_IN_GROUP");
        assertThat(groupOf(valentina)).isEqualTo(gomezGroup);
    }

    @Test
    @DisplayName("Renombrar: el nombre nuevo se ve en el detalle, en el listado y en la ficha de sus socios")
    void renombrar() {
        HttpResponse<String> response = rename(staff, sosaBianchi, "Familia Sosa");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Familia Sosa");
        assertThat(groupName(sosaBianchi)).isEqualTo("Familia Sosa");
        assertThat((String) JsonPath.read(staff.get("/api/members/" + lucia).body(), "$.familyGroup.name"))
                .isEqualTo("Familia Sosa");
        List<String> names = JsonPath.read(catalog(staff, "").body(), "$.items[*].name");
        assertThat(names).contains("Familia Sosa").doesNotContain("Familia Sosa Bianchi");
        assertThat(memberIds(response)).containsExactlyInAnyOrder(lucia, rodrigo);
    }

    @Test
    @DisplayName("Grupo vacío: sacando a todos sus socios el grupo sigue existiendo, activo y con 0 socios")
    void grupoVacio() {
        assertThat(remove(staff, gomezGroup, valentina).statusCode()).isEqualTo(200);

        HttpResponse<String> detail = staff.get(URL + "/" + gomezGroup);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(memberIds(detail)).isEmpty();
        assertThat((Boolean) JsonPath.read(detail.body(), "$.active")).isTrue();
        assertThat(item(catalog(staff, ""), gomezGroup).get("memberCount")).isEqualTo(0);
    }

    // ------------------------------------------------------------------
    //  Listado y detalle
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado: los grupos ordenados por nombre con cuántos socios tiene cada uno, contando los dados de baja; se buscan por nombre")
    void listado() {
        long medina = group("Familia Medina", true);
        jdbc.update("UPDATE members SET family_group_id = ? WHERE id = ?", sosaBianchi, bianchi);

        HttpResponse<String> response = catalog(staff, "");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        List<String> names = JsonPath.read(response.body(), "$.items[*].name");
        assertThat(names).containsExactly("Familia Gómez", "Familia Medina", "Familia Sosa Bianchi");
        assertThat(((Number) JsonPath.read(response.body(), "$.total")).intValue()).isEqualTo(3);
        assertThat(item(response, sosaBianchi).get("memberCount")).isEqualTo(3);
        assertThat(item(response, gomezGroup).get("memberCount")).isEqualTo(1);
        assertThat(item(response, medina).get("memberCount")).isEqualTo(0);

        HttpResponse<String> search = catalog(staff, "sosa");
        assertThat(JsonPath.<List<String>>read(search.body(), "$.items[*].name"))
                .containsExactly("Familia Sosa Bianchi");
    }

    @Test
    @DisplayName("Detalle del grupo: nombre, número y DNI de cada integrante; sin DNI viene null")
    void detalleDelGrupo() {
        HttpResponse<String> response = staff.get(URL + "/" + sosaBianchi);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Familia Sosa Bianchi");
        Map<String, Object> luciaRow = detailMember(response, lucia);
        assertThat(luciaRow).containsEntry("firstName", "Lucía Belén").containsEntry("lastName", "Sosa Bianchi")
                .containsEntry("documentNumber", "46870112");
        assertThat(((Number) luciaRow.get("memberNumber")).intValue()).isEqualTo(1079);
        Map<String, Object> rodrigoRow = detailMember(response, rodrigo);
        assertThat(((Number) rodrigoRow.get("memberNumber")).intValue()).isEqualTo(1078);
        assertThat(rodrigoRow.get("documentNumber")).isNull();
    }

    @Test
    @DisplayName("Socios inactivos: un socio dado de baja sigue en el detalle, marcado INACTIVE")
    void sociosInactivos() {
        jdbc.update("UPDATE members SET family_group_id = ? WHERE id = ?", sosaBianchi, bianchi);

        HttpResponse<String> response = staff.get(URL + "/" + sosaBianchi);

        assertThat(memberIds(response)).containsExactlyInAnyOrder(lucia, rodrigo, bianchi);
        assertThat(detailMember(response, bianchi)).containsEntry("status", "INACTIVE");
        assertThat(detailMember(response, lucia)).containsEntry("status", "ACTIVE");
    }

    @Test
    @DisplayName("Socio dado de baja: no se lo puede agregar (MEMBER_INACTIVE), tampoco al crear un grupo; si ya estaba, se lo puede sacar")
    void socioDadoDeBaja() {
        Errors.verify(add(staff, gomezGroup, bianchi), 409, "MEMBER_INACTIVE");
        Errors.verify(create(staff, "Familia Bianchi", bianchi), 409, "MEMBER_INACTIVE");
        assertThat(groupOf(bianchi)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM family_groups", Integer.class)).isEqualTo(2);

        jdbc.update("UPDATE members SET family_group_id = ? WHERE id = ?", gomezGroup, bianchi);
        assertThat(remove(staff, gomezGroup, bianchi).statusCode()).isEqualTo(200);
        assertThat(groupOf(bianchi)).isNull();
    }

    // ------------------------------------------------------------------
    //  Desactivación
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Desactivar un grupo: el grupo vacío queda desactivado, no se ofrece al elegir un grupo y figura al final del listado")
    void desactivarUnGrupo() {
        long gomezBis = group("Familia Gomez Paz", true);

        HttpResponse<String> response = staff.post(URL + "/" + gomezBis + "/deactivate", "{}");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.active")).isFalse();
        assertThat(jdbc.queryForObject("SELECT is_active FROM family_groups WHERE id = ?", Boolean.class, gomezBis))
                .isFalse();
        List<Number> offered = JsonPath.read(staff.get(URL + "?search=gomez").body(), "$[*].id");
        assertThat(offered.stream().map(Number::longValue).toList()).containsExactly(gomezGroup);
        HttpResponse<String> list = catalog(staff, "");
        List<Number> ids = JsonPath.read(list.body(), "$.items[*].id");
        assertThat(ids.get(ids.size() - 1).longValue()).isEqualTo(gomezBis);
        assertThat(item(list, gomezBis).get("active")).isEqualTo(false);

        Errors.verify(staff.post(URL + "/" + gomezBis + "/deactivate", "{}"), 409, "FAMILY_GROUP_ALREADY_INACTIVE");
    }

    @Test
    @DisplayName("Grupo con socios: con un socio, aunque esté dado de baja, responde FAMILY_GROUP_NOT_EMPTY y sigue activo")
    void grupoConSocios() {
        long onlyInactive = group("Familia Bianchi", true);
        jdbc.update("UPDATE members SET family_group_id = ? WHERE id = ?", onlyInactive, bianchi);

        HttpResponse<String> response = staff.post(URL + "/" + onlyInactive + "/deactivate", "{}");

        Errors.verify(response, 409, "FAMILY_GROUP_NOT_EMPTY");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.memberCount")).intValue()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT is_active FROM family_groups WHERE id = ?", Boolean.class,
                onlyInactive)).isTrue();
        Errors.verify(staff.post(URL + "/" + sosaBianchi + "/deactivate", "{}"), 409, "FAMILY_GROUP_NOT_EMPTY");
    }

    @Test
    @DisplayName("Grupo desactivado: agregarle un socio responde FAMILY_GROUP_INACTIVE y el socio no cambia")
    void grupoDesactivado() {
        long inactive = group("Familia Medina", false);

        Errors.verify(add(staff, inactive, ferreyra), 409, "FAMILY_GROUP_INACTIVE");
        Errors.verify(add(staff, inactive, lucia), 409, "FAMILY_GROUP_INACTIVE");
        assertThat(groupOf(ferreyra)).isNull();
        assertThat(groupOf(lucia)).isEqualTo(sosaBianchi);
    }

    // ------------------------------------------------------------------
    //  Desde la ficha del socio
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Acción desde ficha del socio: crear un grupo nuevo con el socio lo deja dentro en la misma operación")
    void accionDesdeFicha() {
        HttpResponse<String> response = create(staff, "Familia Ferreyra", ferreyra);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        long id = id(response);
        assertThat(memberIds(response)).containsExactly(ferreyra);
        assertThat(groupOf(ferreyra)).isEqualTo(id);

        HttpResponse<String> moved = create(staff, "Familia Sosa", lucia);
        assertThat(moved.statusCode()).as(moved.body()).isEqualTo(201);
        assertThat(groupOf(lucia)).isEqualTo(id(moved));
        assertThat(memberIds(staff.get(URL + "/" + sosaBianchi))).containsExactly(rodrigo);
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Permisos: el contador recibe FORBIDDEN en todas las acciones y nada cambia; el administrador sí puede")
    void permisos() {
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client accountant = loggedIn("contador@gmail.com");

        Errors.verify(catalog(accountant, ""), 403, "FORBIDDEN");
        Errors.verify(accountant.get(URL + "/" + gomezGroup), 403, "FORBIDDEN");
        Errors.verify(create(accountant, "Familia Medina", null), 403, "FORBIDDEN");
        Errors.verify(rename(accountant, gomezGroup, "Familia Gómez Paz"), 403, "FORBIDDEN");
        Errors.verify(add(accountant, gomezGroup, ferreyra), 403, "FORBIDDEN");
        Errors.verify(remove(accountant, gomezGroup, valentina), 403, "FORBIDDEN");
        Errors.verify(accountant.post(URL + "/" + gomezGroup + "/deactivate", "{}"), 403, "FORBIDDEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM family_groups", Integer.class)).isEqualTo(2);
        assertThat(groupName(gomezGroup)).isEqualTo("Familia Gómez");
        assertThat(groupOf(ferreyra)).isNull();
        assertThat(groupOf(valentina)).isEqualTo(gomezGroup);

        Client admin = loggedIn("admin@gmail.com");
        assertThat(add(admin, gomezGroup, ferreyra).statusCode()).isEqualTo(200);
        assertThat(create(admin, "Familia Medina", null).statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("Grupo inexistente: responde 404 FAMILY_GROUP_NOT_FOUND")
    void grupoInexistente() {
        Errors.verify(staff.get(URL + "/9999"), 404, "FAMILY_GROUP_NOT_FOUND");
        Errors.verify(rename(staff, 9999, "Familia Medina"), 404, "FAMILY_GROUP_NOT_FOUND");
        Errors.verify(add(staff, 9999, ferreyra), 404, "FAMILY_GROUP_NOT_FOUND");
        Errors.verify(staff.post(URL + "/9999/deactivate", "{}"), 404, "FAMILY_GROUP_NOT_FOUND");
    }

    @Test
    @DisplayName("Socio inexistente: responde 404 MEMBER_NOT_FOUND y no se crea el grupo")
    void socioInexistente() {
        Errors.verify(add(staff, gomezGroup, 9999), 404, "MEMBER_NOT_FOUND");
        Errors.verify(create(staff, "Familia Medina", 9999L), 404, "MEMBER_NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM family_groups", Integer.class)).isEqualTo(2);
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Client anonymous = new Client(port);
        Errors.verify(catalog(anonymous, ""), 401, "UNAUTHENTICATED");
        Errors.verify(create(anonymous, "Familia Medina", null), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String json(String value) {
        return value == null ? "null" : "\"" + value.replace("\"", "\\\"") + "\"";
    }

    private static HttpResponse<String> create(Client client, String name, Long memberId) {
        return client.post(URL, "{\"name\": " + json(name) + ", \"memberId\": " + memberId + "}");
    }

    private static HttpResponse<String> rename(Client client, long group, String name) {
        return client.put(URL + "/" + group, "{\"name\": " + json(name) + "}");
    }

    private static HttpResponse<String> add(Client client, long group, long member) {
        return client.post(URL + "/" + group + "/members", "{\"memberId\": " + member + "}");
    }

    private static HttpResponse<String> remove(Client client, long group, long member) {
        return client.delete(URL + "/" + group + "/members/" + member);
    }

    private static HttpResponse<String> catalog(Client client, String search) {
        return client.get(URL + "/catalog?search=" + search);
    }

    private static long id(HttpResponse<String> response) {
        return ((Number) JsonPath.read(response.body(), "$.id")).longValue();
    }

    private static List<Long> memberIds(HttpResponse<String> response) {
        List<Number> ids = JsonPath.read(response.body(), "$.members[*].id");
        return ids.stream().map(Number::longValue).toList();
    }

    private static Map<String, Object> detailMember(HttpResponse<String> response, long member) {
        List<Map<String, Object>> rows = JsonPath.read(response.body(), "$.members[?(@.id == " + member + ")]");
        assertThat(rows).as("socio %d en el detalle", member).hasSize(1);
        return rows.get(0);
    }

    private static Map<String, Object> item(HttpResponse<String> response, long group) {
        List<Map<String, Object>> rows = JsonPath.read(response.body(), "$.items[?(@.id == " + group + ")]");
        assertThat(rows).as("grupo %d en el listado", group).hasSize(1);
        return rows.get(0);
    }

    @SuppressWarnings("unchecked")
    private static List<String> fields(HttpResponse<String> response) {
        return (List<String>) JsonPath.read(response.body(), "$.details.fields");
    }

    private long group(String name, boolean active) {
        return jdbc.queryForObject("INSERT INTO family_groups (name, is_active) VALUES (?, ?) RETURNING id",
                Long.class, name, active);
    }

    private long member(String firstName, String lastName, int number, String document, boolean active,
                        Long group) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, document_number, birth_date) "
                + "VALUES (?, ?, ?, DATE '1990-01-01') RETURNING id", Long.class, firstName, lastName, document);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on, left_on, family_group_id) VALUES (?, ?, ?, CAST(? AS member_status), DATE '2020-03-01', "
                + "?, ?) RETURNING id", Long.class, person, number, category, active ? "ACTIVE" : "INACTIVE",
                active ? null : Date.valueOf(LocalDate.of(2025, 6, 30)), group);
    }

    private Long groupOf(long member) {
        Number group = jdbc.queryForObject("SELECT family_group_id FROM members WHERE id = ?", Number.class, member);
        return group == null ? null : group.longValue();
    }

    private String groupName(long group) {
        return jdbc.queryForObject("SELECT name FROM family_groups WHERE id = ?", String.class, group);
    }

    /** Todo lo del socio menos el grupo y la marca de actualización. */
    private Map<String, Object> memberRow(long member) {
        return jdbc.queryForMap("SELECT person_id, member_number, member_category_id, category_overridden, "
                + "status::text AS status, joined_on, left_on, card_token FROM members WHERE id = ?", member);
    }
}
