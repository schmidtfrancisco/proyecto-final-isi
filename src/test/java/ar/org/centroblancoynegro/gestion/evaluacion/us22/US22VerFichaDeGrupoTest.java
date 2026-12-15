package ar.org.centroblancoynegro.gestion.evaluacion.us22;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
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
 * Tests ocultos de la US-22 · Ver ficha de información de un grupo.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Las secciones, las acciones y que la vista sea de solo lectura son de la
 * pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-22 · Ver ficha de información de un grupo")
class US22VerFichaDeGrupoTest {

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
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, conceptos, precios, inscripciones, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, "
                + "billable_concepts RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        category = createCategory("Activo mayor");
        nextMemberNumber = 2200;
    }

    // ------------------------------------------------------------------
    //  Datos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Datos del grupo: nombre, disciplina con ícono y color, cuenta, edades, género, cupo y estado")
    void datosDelGrupo() {
        long account = createAccount("4.1.1.02.001", "Cuotas de actividades");
        long natacion = createDiscipline("Natación", "tabler:swimming", "#1D4ED8", true);
        long group = jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, min_age, max_age, gender, capacity, is_active, "
                        + "income_account_id) VALUES (?, 'Pre-competitivo', 9, 13, 'MIXED', 10, true, ?) RETURNING id",
                Long.class, natacion, account);

        HttpResponse<String> response = staff.get(groupUrl(group));

        assertThat(response.statusCode()).isEqualTo(200);
        String body = response.body();
        assertThat(((Number) JsonPath.read(body, "$.id")).longValue()).isEqualTo(group);
        assertThat((String) JsonPath.read(body, "$.name")).isEqualTo("Pre-competitivo");
        assertThat(((Number) JsonPath.read(body, "$.minAge")).intValue()).isEqualTo(9);
        assertThat(((Number) JsonPath.read(body, "$.maxAge")).intValue()).isEqualTo(13);
        assertThat((String) JsonPath.read(body, "$.gender")).isEqualTo("MIXED");
        assertThat(((Number) JsonPath.read(body, "$.capacity")).intValue()).isEqualTo(10);
        assertThat((Boolean) JsonPath.read(body, "$.isActive")).isTrue();
        Map<String, Object> discipline = JsonPath.read(body, "$.discipline");
        assertThat(((Number) discipline.get("id")).longValue()).isEqualTo(natacion);
        assertThat(discipline.get("name")).isEqualTo("Natación");
        assertThat(discipline.get("icon")).isEqualTo("tabler:swimming");
        assertThat((String) discipline.get("colorHex")).isEqualToIgnoringCase("#1D4ED8");
        assertThat(discipline.get("isActive")).isEqualTo(true);
        Map<String, Object> incomeAccount = JsonPath.read(body, "$.incomeAccount");
        assertThat(((Number) incomeAccount.get("id")).longValue()).isEqualTo(account);
        assertThat(incomeAccount.get("numberCode")).isEqualTo("4.1.1.02.001");
        assertThat(incomeAccount.get("name")).isEqualTo("Cuotas de actividades");
    }

    @Test
    @DisplayName("Datos vacíos: sin edades, género, cupo ni cuenta, la ficha responde igual con esos datos vacíos")
    void datosVacios() {
        long group = createGroup(createDiscipline("Vóley", "tabler:ball-volleyball", "#7E22CE", true), "Mayores mixto",
                null, true);

        HttpResponse<String> response = staff.get(groupUrl(group));

        assertThat(response.statusCode()).isEqualTo(200);
        String body = response.body();
        assertThat((Object) JsonPath.read(body, "$.minAge")).isNull();
        assertThat((Object) JsonPath.read(body, "$.maxAge")).isNull();
        assertThat((Object) JsonPath.read(body, "$.gender")).isNull();
        assertThat((Object) JsonPath.read(body, "$.capacity")).isNull();
        assertThat((Object) JsonPath.read(body, "$.incomeAccount")).isNull();
    }

    @Test
    @DisplayName("Meses de cobro: trae los meses en que se cobra, ordenados")
    void mesesDeCobro() {
        long group = createGroup(createDiscipline("Natación", "tabler:swimming", "#1D4ED8", true), "Pre-competitivo",
                10, true);
        for (int month : new int[] {12, 3, 4, 11}) {
            jdbc.update("INSERT INTO group_billing_months (discipline_group_id, month) VALUES (?, ?)", group, month);
        }

        assertThat((List<Integer>) JsonPath.read(staff.get(groupUrl(group)).body(), "$.billingMonths"))
                .containsExactly(3, 4, 11, 12);
    }

    @Test
    @DisplayName("Grupo inactivo: la ficha se ve igual y viene marcado como inactivo")
    void grupoInactivo() {
        long group = createGroup(createDiscipline("Vóley", "tabler:ball-volleyball", "#7E22CE", true), "Mayores mixto",
                null, false);

        HttpResponse<String> response = staff.get(groupUrl(group));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isFalse();
    }

    @Test
    @DisplayName("Grupo de una disciplina desactivada: el grupo sigue activo, y la disciplina viene marcada como inactiva")
    void grupoDeDisciplinaDesactivada() {
        long group = createGroup(createDiscipline("Tenis", "tabler:ball-tennis", "#A16207", false), "Iniciación",
                null, true);

        String body = staff.get(groupUrl(group)).body();

        assertThat((Boolean) JsonPath.read(body, "$.isActive")).isTrue();
        assertThat((Boolean) JsonPath.read(body, "$.discipline.isActive")).isFalse();
    }

    // ------------------------------------------------------------------
    //  Precios
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Diferentes precios: por defecto, tarifa por categoría y adicionales del grupo, con su precio vigente")
    void diferentesPrecios() {
        long natacion = createDiscipline("Natación", "tabler:swimming", "#1D4ED8", true);
        long group = createGroup(natacion, "Pre-competitivo", 10, true);
        long otherGroup = createGroup(natacion, "Escuelita", 10, true);
        long fullMember = createCategory("Socio pleno");
        long general = concept(group, null, null, true);
        long pleno = concept(group, fullMember, "Socio pleno", false);
        long medioMes = concept(group, null, "Medio mes", false);
        long sinPrecio = concept(group, null, "Matrícula", false);
        concept(otherGroup, null, null, true); // de otro grupo: no tiene que aparecer
        price(general, "15000.00", today.minusMonths(6));
        price(general, "18000.00", today.minusDays(1));
        price(general, "21000.00", today.plusMonths(1)); // aumento programado: todavía no es el vigente
        price(pleno, "9000.00", today.minusMonths(2));
        price(medioMes, "9500.50", today);

        HttpResponse<String> response = staff.get("/api/billable-concepts?type=ACTIVITY&disciplineGroupId=" + group);

        assertThat(response.statusCode()).isEqualTo(200);
        List<Map<String, Object>> items = JsonPath.read(response.body(), "$");
        assertThat(items).extracting(c -> ((Number) c.get("id")).longValue())
                .containsExactlyInAnyOrder(general, pleno, medioMes, sinPrecio);
        assertThat(new BigDecimal(byId(items, general).get("currentPrice").toString())).isEqualByComparingTo("18000.00");
        assertThat(byId(items, general).get("isDefault")).isEqualTo(true);
        assertThat(new BigDecimal(byId(items, pleno).get("currentPrice").toString())).isEqualByComparingTo("9000.00");
        assertThat(((Number) ((Map<String, Object>) byId(items, pleno).get("category")).get("id")).longValue())
                .isEqualTo(fullMember);
        assertThat(new BigDecimal(byId(items, medioMes).get("currentPrice").toString())).isEqualByComparingTo("9500.50");
        assertThat(byId(items, medioMes).get("name")).isEqualTo("Medio mes");
        assertThat(byId(items, sinPrecio).get("currentPrice")).isNull();
    }

    // ------------------------------------------------------------------
    //  Ocupación y cupo
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Ocupación y conteo: cuenta las vigentes (también la baja programada) y no las cerradas ni la que cierra hoy")
    void ocupacion() {
        long group = createGroup(createDiscipline("Natación", "tabler:swimming", "#1D4ED8", true), "Pre-competitivo",
                10, true);
        enroll(group, null);
        enroll(group, null);
        enroll(group, null);
        enroll(group, today.plusDays(20)); // baja programada: sigue vigente
        enroll(group, today.minusMonths(1)); // cerrada
        enroll(group, today); // cierra hoy: ya no cuenta

        String body = staff.get(groupUrl(group)).body();

        assertThat(((Number) JsonPath.read(body, "$.activeEnrollments")).longValue()).isEqualTo(4);
        assertThat(((Number) JsonPath.read(body, "$.capacity")).intValue()).isEqualTo(10);
    }

    @Test
    @DisplayName("Ocupación sin cupo: trae la cantidad de inscriptos y el cupo vacío")
    void ocupacionSinCupo() {
        long group = createGroup(createDiscipline("Vóley", "tabler:ball-volleyball", "#7E22CE", true), "Mayores mixto",
                null, true);
        for (int i = 0; i < 6; i++) {
            enroll(group, null);
        }

        String body = staff.get(groupUrl(group)).body();

        assertThat(((Number) JsonPath.read(body, "$.activeEnrollments")).longValue()).isEqualTo(6);
        assertThat((Object) JsonPath.read(body, "$.capacity")).isNull();
    }

    @Test
    @DisplayName("Cupo excedido: con más inscriptos que cupo, la ficha responde normalmente con los dos números")
    void cupoExcedido() {
        long group = createGroup(createDiscipline("Natación", "tabler:swimming", "#1D4ED8", true), "Pre-competitivo",
                2, true);
        enroll(group, null);
        enroll(group, null);
        enroll(group, null);

        HttpResponse<String> response = staff.get(groupUrl(group));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.activeEnrollments")).longValue()).isEqualTo(3);
        assertThat(((Number) JsonPath.read(response.body(), "$.capacity")).intValue()).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede ver la ficha, el administrador sí")
    void soloSecretariaYAdministrador() {
        long group = createGroup(createDiscipline("Natación", "tabler:swimming", "#1D4ED8", true), "Pre-competitivo",
                10, true);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").get(groupUrl(group)), 403, "FORBIDDEN");
        HttpResponse<String> admin = loggedIn("admin@gmail.com").get(groupUrl(group));
        assertThat(admin.statusCode()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(admin.body(), "$.id")).longValue()).isEqualTo(group);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Grupo inexistente: responde 404 GROUP_NOT_FOUND")
    void grupoInexistente() {
        Errors.verify(staff.get(groupUrl(9999)), 404, "GROUP_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: la ficha responde 401 UNAUTHENTICATED")
    void sinSesion() {
        long group = createGroup(createDiscipline("Natación", "tabler:swimming", "#1D4ED8", true), "Pre-competitivo",
                10, true);

        Errors.verify(new Client(port).get(groupUrl(group)), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String groupUrl(long id) {
        return "/api/discipline-groups/" + id;
    }

    private Map<String, Object> byId(List<Map<String, Object>> list, long id) {
        List<Map<String, Object>> found = list.stream().filter(e -> ((Number) e.get("id")).longValue() == id).toList();
        assertThat(found).as("el concepto %d en la respuesta", id).hasSize(1);
        return found.get(0);
    }

    private long createCategory(String name) {
        return jdbc.queryForObject("INSERT INTO member_categories (name, is_active) VALUES (?, true) RETURNING id",
                Long.class, name);
    }

    private long createAccount(String numberCode, String name) {
        return jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                        + "VALUES (?, ?, 'INCOME', true, true) RETURNING id", Long.class, numberCode, name);
    }

    private long createDiscipline(String name, String icon, String colorHex, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, is_active) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, name, icon, colorHex, active);
    }

    private long createGroup(long disciplineId, String name, Integer capacity, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, capacity, is_active) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, disciplineId, name, capacity, active);
    }

    private long concept(long groupId, Long categoryId, String name, boolean isDefault) {
        return jdbc.queryForObject(
                "INSERT INTO billable_concepts (charge_type, discipline_group_id, member_category_id, name, is_default) "
                        + "VALUES ('ACTIVITY', ?, ?, ?, ?) RETURNING id",
                Long.class, groupId, categoryId, name, isDefault);
    }

    private void price(long conceptId, String amount, LocalDate validFrom) {
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, ?, ?)",
                conceptId, new BigDecimal(amount), Date.valueOf(validFrom));
    }

    private void enroll(long groupId, LocalDate endedOn) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES ('Socio', 'Inscripto', DATE '2014-01-01') "
                        + "RETURNING id", Long.class);
        long member = jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id",
                Long.class, person, nextMemberNumber++, category);
        jdbc.update("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on, ended_on) "
                + "VALUES (?, ?, DATE '2026-03-01', ?)", member, groupId, endedOn == null ? null : Date.valueOf(endedOn));
    }
}
