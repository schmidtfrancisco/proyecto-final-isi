package ar.org.centroblancoynegro.gestion.evaluacion.us49;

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
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-49 · Administrar los meses de cobro de un grupo.
 *
 * Son de caja negra: el grupo, sus meses, sus conceptos, un socio inscripto y
 * sus cargos se cargan con SQL directo; los meses se cambian por HTTP y después
 * se mira la base y la previa de la generación del mes en curso.
 *
 * Datos base: la disciplina Vóley con el grupo Sub-14 (12 a 14 años, cupo 20,
 * cuenta «Vóley»), que se cobra de marzo a diciembre; su tarifa general
 * $18.000; la categoría Activo con su cuota $15.000; la socia Juana Peralta,
 * inscripta en Sub-14.
 *
 * Que el modal muestre marcados los meses guardados, que no se pueda guardar
 * sin cambios o sin meses y que la acción no se ofrezca a otros roles van en
 * la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-49 · Administrar los meses de cobro de un grupo")
class US49AdministrarLosMesesDeCobroDeUnGrupoTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final List<Integer> MARCH_TO_DECEMBER = IntStream.rangeClosed(3, 12).boxed().toList();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    YearMonth thisMonth;

    long groupAccount;

    long volley;

    long sub14;

    long general;

    long peralta;

    long enrollment;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, meses, conceptos, inscripciones, cargos).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, disciplines, "
                + "billable_concepts, billing_periods RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        thisMonth = YearMonth.from(today);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");

        jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?)",
                thisMonth.getYear(), thisMonth.getMonthValue(), Date.valueOf(thisMonth.atDay(10)));
        long categoryAccount = createAccount("4.1.1.01.001", "Cuotas sociales");
        groupAccount = createAccount("4.1.2.04.001", "Vóley");
        long activo = jdbc.queryForObject("INSERT INTO member_categories (name, min_age, is_active, "
                + "income_account_id) VALUES ('Activo', 18, true, ?) RETURNING id", Long.class, categoryAccount);
        long fee = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                + "VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, activo);
        price(fee, "15000");

        volley = jdbc.queryForObject("INSERT INTO disciplines (name, icon, color_hex, is_active) "
                + "VALUES ('Vóley', 'tabler:ball-volleyball', '#1D4ED8', true) RETURNING id", Long.class);
        sub14 = group("Sub-14", true, MARCH_TO_DECEMBER);
        general = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default, "
                + "is_active) VALUES ('ACTIVITY', ?, true, true) RETURNING id", Long.class, sub14);
        price(general, "18000");

        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) "
                + "VALUES ('Juana', 'Peralta', DATE '1980-01-01') RETURNING id", Long.class);
        peralta = jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, "
                + "joined_on) VALUES (?, 4901, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person,
                activo);
        enrollment = jdbc.queryForObject("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on) "
                + "VALUES (?, ?, ?) RETURNING id", Long.class, peralta, sub14, Date.valueOf(today.minusMonths(2)));
    }

    // ------------------------------------------------------------------
    //  Ver, quitar y agregar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Ver los meses actuales: la ficha del grupo trae los meses en que se cobra, de menor a mayor")
    void verLosMesesActuales() {
        HttpResponse<String> response = staff.get("/api/discipline-groups/" + sub14);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat((List<Integer>) JsonPath.read(response.body(), "$.billingMonths"))
                .containsExactlyElementsOf(MARCH_TO_DECEMBER);
    }

    @Test
    @DisplayName("Quitar un mes: deja de cobrarse en ese mes, y la respuesta es el grupo con los meses nuevos")
    void quitarUnMes() {
        HttpResponse<String> response = update(staff, sub14, IntStream.rangeClosed(4, 12).boxed().toList());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.id")).longValue()).isEqualTo(sub14);
        assertThat((List<Integer>) JsonPath.read(response.body(), "$.billingMonths"))
                .containsExactlyElementsOf(IntStream.rangeClosed(4, 12).boxed().toList());
        assertThat(months(sub14)).containsExactlyElementsOf(IntStream.rangeClosed(4, 12).boxed().toList());
    }

    @Test
    @DisplayName("Quitar un mes: si se quita el mes en curso, la generación del mes ya no le factura la actividad")
    void quitarElMesEnCursoNoSeFactura() {
        replaceMonths(sub14, IntStream.rangeClosed(1, 12).boxed().toList());
        List<Integer> withoutCurrent = IntStream.rangeClosed(1, 12).filter(m -> m != thisMonth.getMonthValue())
                .boxed().toList();

        HttpResponse<String> response = update(staff, sub14, withoutCurrent);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        String preview = preview();
        assertThat(((Number) JsonPath.read(preview, "$.activity.count")).intValue()).isZero();
        assertThat(((Number) JsonPath.read(preview, "$.membership.count")).intValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("Agregar un mes: pasa a cobrarse en ese mes, y la generación del mes en curso le factura la actividad")
    void agregarUnMes() {
        List<Integer> withoutCurrent = IntStream.rangeClosed(1, 12).filter(m -> m != thisMonth.getMonthValue())
                .boxed().toList();
        replaceMonths(sub14, withoutCurrent);

        HttpResponse<String> response = update(staff, sub14, IntStream.rangeClosed(1, 12).boxed().toList());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(months(sub14)).containsExactlyElementsOf(IntStream.rangeClosed(1, 12).boxed().toList());
        assertThat(((Number) JsonPath.read(preview(), "$.activity.count")).intValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("Quitar un mes y agregar otro a la vez: queda exactamente lo elegido, sin meses repetidos")
    void quitarYAgregarALaVez() {
        HttpResponse<String> response = update(staff, sub14, List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(months(sub14)).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM group_billing_months WHERE discipline_group_id = ?",
                Integer.class, sub14)).isEqualTo(11);
    }

    @Test
    @DisplayName("Quitar todos: sin ningún mes responde VALIDATION_ERROR en months y los meses no cambian")
    void quitarTodos() {
        HttpResponse<String> response = update(staff, sub14, List.of());

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(fields(response)).contains("months");
        assertThat(months(sub14)).containsExactlyElementsOf(MARCH_TO_DECEMBER);
    }

    // ------------------------------------------------------------------
    //  Lo que no se toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Los cargos ya emitidos no se tocan: el cargo de actividad del mes que se quita sigue igual y pendiente")
    void losCargosYaEmitidosNoSeTocan() {
        long charge = activityCharge();
        Map<String, Object> before = chargeRow(charge);
        List<Integer> withoutCurrent = MARCH_TO_DECEMBER.stream().filter(m -> m != thisMonth.getMonthValue())
                .collect(Collectors.toList());
        if (withoutCurrent.isEmpty()) {
            withoutCurrent = List.of(1);
        }

        HttpResponse<String> response = update(staff, sub14, withoutCurrent);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(chargeRow(charge)).isEqualTo(before);
        assertThat(chargeRow(charge)).containsEntry("status", "PENDING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM charges", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("El grupo no se toca: nombre, edades, cupo, cuenta, estado, conceptos e inscripciones siguen igual")
    void elGrupoNoSeToca() {
        Map<String, Object> group = groupRow(sub14);
        List<Map<String, Object>> concepts = jdbc.queryForList("SELECT * FROM billable_concepts "
                + "WHERE discipline_group_id = ? ORDER BY id", sub14);
        List<Map<String, Object>> enrollments = jdbc.queryForList("SELECT * FROM enrollments "
                + "WHERE discipline_group_id = ? ORDER BY id", sub14);

        HttpResponse<String> response = update(staff, sub14, List.of(6, 7, 8));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(groupRow(sub14)).isEqualTo(group);
        assertThat(jdbc.queryForList("SELECT * FROM billable_concepts WHERE discipline_group_id = ? ORDER BY id",
                sub14)).isEqualTo(concepts);
        assertThat(jdbc.queryForList("SELECT * FROM enrollments WHERE discipline_group_id = ? ORDER BY id", sub14))
                .isEqualTo(enrollments);
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Sub-14");
    }

    @Test
    @DisplayName("El grupo no se toca: los meses de otro grupo siguen igual")
    void otroGrupoNoSeToca() {
        long sub16 = group("Sub-16", true, List.of(1, 2, 3));

        assertThat(update(staff, sub14, List.of(5)).statusCode()).isEqualTo(200);

        assertThat(months(sub16)).containsExactly(1, 2, 3);
    }

    @Test
    @DisplayName("Grupo desactivado: a un grupo desactivado también se le pueden cambiar los meses, y sigue desactivado")
    void grupoDesactivado() {
        long inactive = group("Veteranos", false, List.of(1, 2, 3));

        HttpResponse<String> response = update(staff, inactive, List.of(4, 5));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(months(inactive)).containsExactly(4, 5);
        assertThat(jdbc.queryForObject("SELECT is_active FROM discipline_groups WHERE id = ?", Boolean.class,
                inactive)).isFalse();
    }

    @Test
    @DisplayName("Permisos: el contador recibe FORBIDDEN y nada cambia; el administrador sí puede")
    void permisos() {
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(update(loggedIn("contador@gmail.com"), sub14, List.of(1)), 403, "FORBIDDEN");
        assertThat(months(sub14)).containsExactlyElementsOf(MARCH_TO_DECEMBER);

        HttpResponse<String> admin = update(loggedIn("admin@gmail.com"), sub14, List.of(1));
        assertThat(admin.statusCode()).as(admin.body()).isEqualTo(200);
        assertThat(months(sub14)).containsExactly(1);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Meses fuera de 1 a 12 o repetidos: responde VALIDATION_ERROR en months y los meses no cambian")
    void mesesInvalidos() {
        for (String months : new String[] {"[0, 5]", "[5, 13]", "[5, 5, 6]", "null"}) {
            HttpResponse<String> response = staff.put(url(sub14), "{\"months\": " + months + "}");
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).as(months).contains("months");
        }
        assertThat(months(sub14)).containsExactlyElementsOf(MARCH_TO_DECEMBER);
    }

    @Test
    @DisplayName("Grupo inexistente: responde 404 GROUP_NOT_FOUND")
    void grupoInexistente() {
        Errors.verify(update(staff, 9999, List.of(1)), 404, "GROUP_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no cambia nada")
    void sinSesion() {
        Errors.verify(update(new Client(port), sub14, List.of(1)), 401, "UNAUTHENTICATED");
        assertThat(months(sub14)).containsExactlyElementsOf(MARCH_TO_DECEMBER);
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String url(long group) {
        return "/api/discipline-groups/" + group + "/billing-months";
    }

    private static HttpResponse<String> update(Client client, long group, List<Integer> months) {
        return client.put(url(group), "{\"months\": " + months + "}");
    }

    private String preview() {
        HttpResponse<String> response = staff.get("/api/billing-periods/" + thisMonth.getYear() + "/"
                + thisMonth.getMonthValue() + "/preview");
        assertThat(response.statusCode()).as("previa: " + response.body()).isEqualTo(200);
        return response.body();
    }

    @SuppressWarnings("unchecked")
    private static List<String> fields(HttpResponse<String> response) {
        return (List<String>) JsonPath.read(response.body(), "$.details.fields");
    }

    private List<Integer> months(long group) {
        return jdbc.queryForList("SELECT month FROM group_billing_months WHERE discipline_group_id = ? ORDER BY month",
                Integer.class, group);
    }

    private void replaceMonths(long group, List<Integer> months) {
        jdbc.update("DELETE FROM group_billing_months WHERE discipline_group_id = ?", group);
        for (int month : months) {
            jdbc.update("INSERT INTO group_billing_months (discipline_group_id, month) VALUES (?, ?)", group, month);
        }
    }

    private Map<String, Object> groupRow(long group) {
        return jdbc.queryForMap("SELECT discipline_id, name, min_age, max_age, gender::text AS gender, capacity, "
                + "is_active, income_account_id FROM discipline_groups WHERE id = ?", group);
    }

    private Map<String, Object> chargeRow(long charge) {
        return jdbc.queryForMap("SELECT enrollment_id, concept_id, description, amount, income_account_id, "
                + "status::text AS status FROM charges WHERE id = ?", charge);
    }

    private long createAccount(String numberCode, String name) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, 'INCOME', true, true) RETURNING id", Long.class, numberCode, name);
    }

    private void price(long concept, String amount) {
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, ?, ?)", concept,
                new BigDecimal(amount), Date.valueOf(today.minusYears(1)));
    }

    private long group(String name, boolean active, List<Integer> months) {
        long id = jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, min_age, max_age, "
                + "capacity, is_active, income_account_id) VALUES (?, ?, 12, 14, 20, ?, ?) RETURNING id", Long.class,
                volley, name, active, groupAccount);
        replaceMonths(id, months);
        return id;
    }

    /** El cargo de actividad del mes en curso de Juana, ya emitido. */
    private long activityCharge() {
        long period = jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class,
                thisMonth.getYear(), thisMonth.getMonthValue());
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, peralta);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, "
                + "charge_type, enrollment_id, concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'ACTIVITY', ?, ?, 'Vóley - Sub-14', 18000, ?, 'PENDING') RETURNING id",
                Long.class, period, peralta, person, enrollment, general, groupAccount);
    }
}
