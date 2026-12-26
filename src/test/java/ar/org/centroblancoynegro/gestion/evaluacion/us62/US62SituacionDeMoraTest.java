package ar.org.centroblancoynegro.gestion.evaluacion.us62;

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
 * Tests ocultos de la US-62 · Ver situación de mora de un socio en su ficha.
 *
 * Son de caja negra: los cargos se cargan con SQL directo, con vencimientos
 * relativos a hoy en la zona horaria del club, y la situación se pide por HTTP.
 * La tolerancia configurada es de 10 días.
 *
 * Dónde se muestra la situación en la ficha (resumen y pestaña de cuenta) va
 * en la lista de verificación; acá se prueba que la respuesta traiga lo que
 * la pantalla necesita.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-62 · Ver situación de mora de un socio en su ficha")
class US62SituacionDeMoraTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long incomeAccount;

    long category;

    long concept;

    long member;

    int nextPeriod;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cargos, cobros, inscripciones, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billing_periods, "
                + "billable_concepts, disciplines, payment_methods, financial_accounts, payments RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name, grace_period_days) VALUES (1, 'Centro Blanco y Negro', 10) "
                + "ON CONFLICT (id) DO UPDATE SET grace_period_days = 10");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = jdbc.queryForObject("SELECT id FROM users WHERE email = 'secretaria@gmail.com'", Long.class);
        staff = loggedIn("secretaria@gmail.com");

        incomeAccount = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, "
                + "is_active) VALUES ('4.1.1.01.001', 'Cuotas sociales', 'INCOME', true, true) RETURNING id", Long.class);
        category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, incomeAccount);
        concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VARIOS', 'Varios', ?) RETURNING id", Long.class, incomeAccount);
        nextPeriod = 0;
        nextMemberNumber = 6201;
        member = createMember("Juana", "Peralta", "ACTIVE");
    }

    // ------------------------------------------------------------------
    //  La situación
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Dónde se ve: la respuesta trae la situación, los días de atraso, desde cuándo y la tolerancia vigente")
    void dondeSeVe() {
        pending(member, "MEMBERSHIP", today.minusDays(15), null);

        String body = status(member);

        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("DELINQUENT");
        assertThat(((Number) JsonPath.read(body, "$.daysOverdue")).intValue()).isEqualTo(15);
        assertThat((String) JsonPath.read(body, "$.oldestDueDate")).isEqualTo(today.minusDays(15).toString());
        assertThat(((Number) JsonPath.read(body, "$.gracePeriodDays")).intValue()).isEqualTo(10);
    }

    @Test
    @DisplayName("Sin atraso: con cargos pendientes que todavía no vencieron, al día y con cero días")
    void sinAtraso() {
        pending(member, "MEMBERSHIP", today.plusDays(1), null);

        assertSituation(member, "UP_TO_DATE", 0, null);
    }

    @Test
    @DisplayName("Vence hoy: si el cargo más viejo vence hoy, sigue al día")
    void venceHoy() {
        pending(member, "MEMBERSHIP", today, null);

        assertSituation(member, "UP_TO_DATE", 0, null);
    }

    @Test
    @DisplayName("En tolerancia: vencido hace menos días que la tolerancia, en tolerancia con sus días")
    void enTolerancia() {
        pending(member, "MEMBERSHIP", today.minusDays(5), null);

        assertSituation(member, "GRACE", 5, today.minusDays(5));
    }

    @Test
    @DisplayName("Último día de tolerancia: vencido hace exactamente 10 días, todavía en tolerancia")
    void ultimoDiaDeTolerancia() {
        pending(member, "MEMBERSHIP", today.minusDays(10), null);

        assertSituation(member, "GRACE", 10, today.minusDays(10));
    }

    @Test
    @DisplayName("Moroso: vencido hace 11 días, moroso con 11 días de atraso")
    void moroso() {
        pending(member, "MEMBERSHIP", today.minusDays(11), null);

        assertSituation(member, "DELINQUENT", 11, today.minusDays(11));
    }

    @Test
    @DisplayName("Sin cargos pendientes: al día, cero días y sin fecha")
    void sinCargosPendientes() {
        assertSituation(member, "UP_TO_DATE", 0, null);
    }

    // ------------------------------------------------------------------
    //  Cómo se cuenta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Vencimiento propio del cargo: manda el del cargo, sea antes o después que el del período")
    void vencimientoPropioDelCargo() {
        long later = createMember("Tomás", "Domínguez", "ACTIVE");
        pending(member, "MEMBERSHIP", today.minusDays(30), today.minusDays(3));
        pending(later, "MEMBERSHIP", today.plusDays(5), today.minusDays(20));

        assertSituation(member, "GRACE", 3, today.minusDays(3));
        assertSituation(later, "DELINQUENT", 20, today.minusDays(20));
    }

    @Test
    @DisplayName("Manda el más viejo: con cargos vencidos hace 40 y 10 días, el atraso es de 40")
    void mandaElMasViejo() {
        pending(member, "MEMBERSHIP", today.minusDays(10), null);
        pending(member, "OTHER", today.minusDays(40), null);

        assertSituation(member, "DELINQUENT", 40, today.minusDays(40));
    }

    @Test
    @DisplayName("Desde cuándo: la fecha es la del vencimiento del cargo pendiente más viejo")
    void desdeCuando() {
        pending(member, "MEMBERSHIP", today.minusDays(25), null);
        pending(member, "MEMBERSHIP", today.minusDays(55), null);
        pending(member, "MEMBERSHIP", today.minusDays(4), null);

        assertThat((String) JsonPath.read(status(member), "$.oldestDueDate")).isEqualTo(today.minusDays(55).toString());
    }

    @Test
    @DisplayName("Cargos esporádicos cuentan: con la cuota paga y un cargo esporádico vencido hace 15 días, moroso")
    void cargosEsporadicosCuentan() {
        paid(member, today.minusDays(40));
        pending(member, "OTHER", today.minusDays(15), null);

        assertSituation(member, "DELINQUENT", 15, today.minusDays(15));
    }

    @Test
    @DisplayName("Cargos adelantados no cuentan: los que vencen más adelante no generan atraso")
    void cargosAdelantadosNoCuentan() {
        pending(member, "MEMBERSHIP", today.minusDays(3), null);
        pending(member, "MEMBERSHIP", today.plusDays(20), null);
        pending(member, "MEMBERSHIP", today.plusDays(50), null);

        assertSituation(member, "GRACE", 3, today.minusDays(3));
    }

    @Test
    @DisplayName("Pagados y anulados no cuentan: con su único cargo vencido pagado o anulado, al día")
    void pagadosYAnuladosNoCuentan() {
        long other = createMember("Tomás", "Domínguez", "ACTIVE");
        paid(member, today.minusDays(40));
        cancelled(other, today.minusDays(40));

        assertSituation(member, "UP_TO_DATE", 0, null);
        assertSituation(other, "UP_TO_DATE", 0, null);
    }

    @Test
    @DisplayName("Actividades cuentan: con la cuota paga y una actividad vencida hace 15 días, moroso")
    void actividadesCuentan() {
        paid(member, today.minusDays(40));
        pending(member, "ACTIVITY", today.minusDays(15), null);

        assertSituation(member, "DELINQUENT", 15, today.minusDays(15));
    }

    @Test
    @DisplayName("Tolerancia vigente: si la tolerancia pasa de 10 a 20 días, el mismo socio pasa de moroso a en tolerancia")
    void toleranciaVigente() {
        pending(member, "MEMBERSHIP", today.minusDays(15), null);
        assertSituation(member, "DELINQUENT", 15, today.minusDays(15));

        jdbc.update("UPDATE club_settings SET grace_period_days = 20 WHERE id = 1");

        String body = status(member);
        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("GRACE");
        assertThat(((Number) JsonPath.read(body, "$.daysOverdue")).intValue()).isEqualTo(15);
        assertThat(((Number) JsonPath.read(body, "$.gracePeriodDays")).intValue()).isEqualTo(20);
    }

    // ------------------------------------------------------------------
    //  Casos del socio, no escribe nada y permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Socio dado de baja: con cargos vencidos muestra igual su atraso y su situación")
    void socioDadoDeBaja() {
        long gone = createMember("Ana", "Ríos", "INACTIVE");
        pending(gone, "MEMBERSHIP", today.minusDays(30), null);

        assertSituation(gone, "DELINQUENT", 30, today.minusDays(30));
    }

    @Test
    @DisplayName("Consultar no modifica: el socio moroso y sus cargos quedan iguales después de consultar")
    void consultarNoModifica() {
        pending(member, "MEMBERSHIP", today.minusDays(30), null);
        pending(member, "OTHER", today.minusDays(5), null);
        List<Map<String, Object>> members = jdbc.queryForList("SELECT * FROM members ORDER BY id");
        List<Map<String, Object>> charges = jdbc.queryForList("SELECT * FROM charges ORDER BY id");

        status(member);
        status(member);

        assertThat(jdbc.queryForList("SELECT * FROM members ORDER BY id")).isEqualTo(members);
        assertThat(jdbc.queryForList("SELECT * FROM charges ORDER BY id")).isEqualTo(charges);
    }

    @Test
    @DisplayName("Secretaría y administrador: el administrador la ve; contador, portero y cobrador reciben FORBIDDEN")
    void permisos() {
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        assertThat(loggedIn("admin@gmail.com").get(url(member)).statusCode()).isEqualTo(200);
        for (String role : List.of("ACCOUNTANT", "GATEKEEPER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Errors.verify(loggedIn(email).get(url(member)), 403, "FORBIDDEN");
        }
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Socio inexistente: responde MEMBER_NOT_FOUND")
    void socioInexistente() {
        Errors.verify(staff.get(url(99999)), 404, "MEMBER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(url(member)), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String url(long memberId) {
        return "/api/members/" + memberId + "/account-status";
    }

    private String status(long memberId) {
        HttpResponse<String> response = staff.get(url(memberId));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    private void assertSituation(long memberId, String status, int days, LocalDate oldest) {
        String body = status(memberId);
        assertThat((String) JsonPath.read(body, "$.status")).as("situación").isEqualTo(status);
        assertThat(((Number) JsonPath.read(body, "$.daysOverdue")).intValue()).as("días de atraso").isEqualTo(days);
        Object oldestDueDate = JsonPath.read(body, "$.oldestDueDate");
        if (oldest == null) {
            assertThat(oldestDueDate).as("vencimiento más viejo").isNull();
        } else {
            assertThat(oldestDueDate).as("vencimiento más viejo").isEqualTo(oldest.toString());
        }
    }

    private long createMember(String firstName, String lastName, String status) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) "
                + "VALUES (?, ?, DATE '1985-04-10') RETURNING id", Long.class, firstName, lastName);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on, "
                + "left_on) VALUES (?, ?, ?, ?::member_status, DATE '2020-01-01', ?) RETURNING id", Long.class, person,
                nextMemberNumber++, category, status, "INACTIVE".equals(status) ? Date.valueOf(today.minusDays(1)) : null);
    }

    /** Un período nuevo con ese vencimiento; el año y el mes no importan para la mora. */
    private long period(LocalDate dueDate) {
        int index = nextPeriod++;
        return jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) RETURNING id",
                Long.class, 2040 + index / 12, index % 12 + 1, Date.valueOf(dueDate));
    }

    /** Un cargo pendiente con el vencimiento del período y, si se indica, un vencimiento propio. */
    private long pending(long memberId, String type, LocalDate periodDue, LocalDate ownDue) {
        return charge(memberId, type, periodDue, ownDue, "PENDING", null, null);
    }

    private void paid(long memberId, LocalDate periodDue) {
        long method = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, is_active) "
                + "VALUES ('CASH' || nextval('payment_methods_id_seq'), 'Efectivo', 'CASH', true) RETURNING id", Long.class);
        long cashAccount = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, "
                + "is_active) VALUES ('1.1.1.01.' || lpad(nextval('accounts_id_seq')::text, 3, '0'), 'Caja', 'ASSET', "
                + "true, true) RETURNING id", Long.class);
        long box = jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id, is_active) "
                + "VALUES ('CAJA' || ?, 'Caja', 'CASH', ?, true) RETURNING id", Long.class, cashAccount, cashAccount);
        long payment = jdbc.queryForObject("INSERT INTO payments (receipt_number, payer_person_id, payment_method_id, "
                + "financial_account_id, paid_on, total_amount, received_by_user_id) VALUES (?, ?, ?, ?, ?, 15000, ?) "
                + "RETURNING id", Long.class, "S-" + method, personOf(memberId), method, box,
                Date.valueOf(today.minusDays(1)), staffUser);
        charge(memberId, "MEMBERSHIP", periodDue, null, "PAID", payment, null);
    }

    private void cancelled(long memberId, LocalDate periodDue) {
        charge(memberId, "MEMBERSHIP", periodDue, null, "CANCELLED", null, today.minusDays(1));
    }

    private long charge(long memberId, String type, LocalDate periodDue, LocalDate ownDue, String status, Long paymentId,
                        LocalDate cancelledOn) {
        Long enrollment = "ACTIVITY".equals(type) ? enrollment(memberId) : null;
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "enrollment_id, concept_id, description, amount, income_account_id, status, payment_id, due_date, "
                + "cancelled_on, cancelled_reason) VALUES (?, ?, ?, ?::charge_type, ?, ?, 'Cargo', 15000, ?, "
                + "?::charge_status, ?, ?, ?, ?) RETURNING id", Long.class,
                period(periodDue), memberId, personOf(memberId), type, enrollment, concept, incomeAccount, status,
                paymentId, ownDue == null ? null : Date.valueOf(ownDue),
                cancelledOn == null ? null : Date.valueOf(cancelledOn), cancelledOn == null ? null : "Error");
    }

    private long enrollment(long memberId) {
        long discipline = jdbc.queryForObject("INSERT INTO disciplines (name, icon, color_hex, is_active) "
                + "VALUES ('Vóley ' || nextval('disciplines_id_seq'), 'tabler:ball', '#1D4ED8', true) RETURNING id",
                Long.class);
        long group = jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name, capacity, is_active) "
                + "VALUES (?, 'Sub-14', 20, true) RETURNING id", Long.class, discipline);
        return jdbc.queryForObject("INSERT INTO enrollments (member_id, discipline_group_id, enrolled_on) "
                + "VALUES (?, ?, DATE '2026-01-01') RETURNING id", Long.class, memberId, group);
    }

    private long personOf(long memberId) {
        return jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
    }
}
