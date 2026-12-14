package ar.org.centroblancoynegro.gestion.evaluacion.us47;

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
import java.util.HashMap;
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
 * Tests ocultos de la US-47 · Ver los cargos de un socio en su ficha.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Las acciones (anular, emitir, ver el recibo) y los mensajes de la pantalla
 * van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-47 · Ver los cargos de un socio en su ficha")
class US47VerCargosDelSocioTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long category;

    long account;

    long concept;

    long paymentMethod;

    long financialAccount;

    int nextMemberNumber;

    int nextReceipt;

    final Map<String, Long> periods = new HashMap<>();

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (socios, cargos, pagos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "billing_periods, payment_methods, financial_accounts RESTART IDENTITY CASCADE");
        periods.clear();
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        category = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES ('Activo mayor', true) RETURNING id", Long.class);
        account = jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                        + "VALUES ('4.1.1.01.001', 'Cuotas sociales', 'INCOME', true, true) RETURNING id", Long.class);
        concept = jdbc.queryForObject(
                "INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                        + "VALUES ('MEMBERSHIP', ?, true) RETURNING id", Long.class, category);
        long cashAccount = jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                        + "VALUES ('1.1.1.01.001', 'Caja', 'ASSET', true, true) RETURNING id", Long.class);
        financialAccount = jdbc.queryForObject(
                "INSERT INTO financial_accounts (name, account_type, account_id) VALUES ('Caja sede', 'CASH', ?) "
                        + "RETURNING id", Long.class, cashAccount);
        paymentMethod = jdbc.queryForObject(
                "INSERT INTO payment_methods (code, name, financial_account_type) VALUES ('CASH', 'Efectivo', 'CASH') "
                        + "RETURNING id", Long.class);
        nextMemberNumber = 4700;
        nextReceipt = 1;
    }

    // ------------------------------------------------------------------
    //  Pendientes
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Todos los pendientes: de cualquier año, solo los del socio y ni pagados ni anulados")
    void todosLosPendientes() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        long other = createMember(createPerson("Otro", "Socio", LocalDate.of(1980, 1, 1)));
        long child = createMember(createPerson("Rodrigo", "Sosa", LocalDate.now(CLUB_ZONE).minusYears(12)));
        long a = pending(member, person, 2024, 3, "Cuota social marzo 2024", "11500.00", null);
        long b = pending(member, person, 2025, 11, "Cuota social noviembre 2025", "11500.00", null);
        long c = pending(member, person, 2026, 9, "Rifa aniversario", "11600.00", null);
        paid(member, person, 2026, 7, "Cuota social julio 2026", "11500.00", LocalDate.of(2026, 8, 5));
        cancelled(member, person, 2026, 4, "Cuota social abril 2026", "10900.00", LocalDate.of(2026, 4, 14), "Duplicado");
        pending(other, other, 2026, 9, "Cuota de otro socio", "9000.00", null);
        pending(child, person, 2026, 9, "Cuota del hijo, a nombre del padre", "7000.00", null);

        HttpResponse<String> response = staff.get(pendingUrl(member));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((List<Integer>) JsonPath.read(response.body(), "$.items[*].id")).extracting(Integer::longValue)
                .containsExactlyInAnyOrder(a, b, c);
    }

    @Test
    @DisplayName("Detalle de cada cargo: período, descripción, importe y vencimiento")
    void detalleDeCadaCargo() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        long id = pending(member, person, 2025, 11, "Cuota social noviembre 2025", "11500.50", null);

        Map<String, Object> item = JsonPath.read(staff.get(pendingUrl(member)).body(), "$.items[0]");

        assertThat(((Number) item.get("id")).longValue()).isEqualTo(id);
        Map<String, Object> period = (Map<String, Object>) item.get("period");
        assertThat(((Number) period.get("year")).intValue()).isEqualTo(2025);
        assertThat(((Number) period.get("month")).intValue()).isEqualTo(11);
        assertThat(item.get("description")).isEqualTo("Cuota social noviembre 2025");
        assertThat(new BigDecimal(item.get("amount").toString())).isEqualByComparingTo("11500.50");
        assertThat(item.get("dueDate")).isEqualTo("2025-11-10");
    }

    @Test
    @DisplayName("Vencimiento efectivo: si el cargo tiene vencimiento propio se ve ese, si no el del período")
    void vencimientoEfectivo() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        long own = pending(member, person, 2026, 9, "Rifa aniversario", "11600.00", LocalDate.of(2026, 9, 20));
        long fromPeriod = pending(member, person, 2026, 8, "Cuota social agosto 2026", "11500.00", null);

        List<Map<String, Object>> items = JsonPath.read(staff.get(pendingUrl(member)).body(), "$.items");

        assertThat(byId(items, own).get("dueDate")).isEqualTo("2026-09-20");
        assertThat(byId(items, fromPeriod).get("dueDate")).isEqualTo("2026-08-10");
    }

    @Test
    @DisplayName("Orden de los pendientes: del período más viejo al más reciente")
    void ordenDeLosPendientes() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        long september = pending(member, person, 2026, 9, "Rifa", "11600.00", null);
        long november = pending(member, person, 2025, 11, "Cuota noviembre", "11500.00", null);
        long august = pending(member, person, 2026, 8, "Cuota agosto", "11500.00", null);

        assertThat((List<Integer>) JsonPath.read(staff.get(pendingUrl(member)).body(), "$.items[*].id"))
                .extracting(Integer::longValue).containsExactly(november, august, september);
    }

    @Test
    @DisplayName("Los pendientes no se paginan: vienen todos aunque sean muchos")
    void pendientesNoSePaginan() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        for (int month = 1; month <= 12; month++) {
            pending(member, person, 2025, month, "Cuota " + month + "/2025", "10000.00", null);
        }
        for (int month = 1; month <= 7; month++) {
            paid(member, person, 2024, month, "Cuota " + month + "/2024", "9000.00", LocalDate.of(2024, month, 20));
        }

        assertThat((List<Object>) JsonPath.read(staff.get(pendingUrl(member)).body(), "$.items")).hasSize(12);
        staff.get(historyUrl(member) + "?page=1");
        assertThat((List<Object>) JsonPath.read(staff.get(pendingUrl(member)).body(), "$.items")).hasSize(12);
    }

    @Test
    @DisplayName("Total sin anulados ni pagados: el total adeudado suma solo los pendientes")
    void totalSinAnuladosNiPagados() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        pending(member, person, 2025, 11, "Cuota noviembre", "11500.50", null);
        pending(member, person, 2026, 8, "Cuota agosto", "11500.25", null);
        pending(member, person, 2026, 9, "Rifa", "11600.00", null);
        paid(member, person, 2026, 7, "Cuota julio", "11500.00", LocalDate.of(2026, 8, 5));
        cancelled(member, person, 2026, 4, "Cuota abril", "10900.00", LocalDate.of(2026, 4, 14), "Duplicado");

        String body = staff.get(pendingUrl(member)).body();

        assertThat(new BigDecimal(JsonPath.read(body, "$.totalDue").toString())).isEqualByComparingTo("34600.75");
    }

    @Test
    @DisplayName("Socio sin cargos pendientes: lista vacía y total adeudado en cero")
    void socioSinCargosPendientes() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        paid(member, person, 2026, 7, "Cuota julio", "11500.00", LocalDate.of(2026, 8, 5));

        String body = staff.get(pendingUrl(member)).body();

        assertThat((List<Object>) JsonPath.read(body, "$.items")).isEmpty();
        assertThat(new BigDecimal(JsonPath.read(body, "$.totalDue").toString())).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("A quién se le reclama: un socio menor trae a su responsable primario; un mayor, nada")
    void aQuienSeLeReclama() {
        long gabriela = createPerson("Gabriela Noemí", "Bianchi", LocalDate.of(1984, 2, 19));
        long marcelo = createPerson("Marcelo Fabián", "Sosa", LocalDate.of(1982, 7, 8));
        long child = createMember(createPerson("Rodrigo", "Sosa Bianchi", LocalDate.now(CLUB_ZONE).minusYears(14)));
        guardian(child, marcelo, "Padre", false);
        guardian(child, gabriela, "Madre", true);
        long adult = createMember(marcelo);

        Map<String, Object> billedTo = JsonPath.read(staff.get(pendingUrl(child)).body(), "$.billedTo");

        assertThat(((Number) billedTo.get("id")).longValue()).isEqualTo(gabriela);
        assertThat(billedTo.get("firstName")).isEqualTo("Gabriela Noemí");
        assertThat(billedTo.get("lastName")).isEqualTo("Bianchi");
        assertThat(billedTo.get("relationship")).isEqualTo("Madre");
        assertThat((Object) JsonPath.read(staff.get(pendingUrl(adult)).body(), "$.billedTo")).isNull();
    }

    // ------------------------------------------------------------------
    //  Histórico
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Ver el histórico: solo pagados y anulados, de a 5, con el total de cargos del histórico")
    void verElHistorico() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        for (int month = 1; month <= 5; month++) {
            paid(member, person, 2026, month, "Cuota " + month, "11500.00", LocalDate.of(2026, month, 20));
        }
        cancelled(member, person, 2026, 6, "Cuota 6 duplicada", "11500.00", LocalDate.of(2026, 6, 14), "Duplicado");
        cancelled(member, person, 2026, 7, "Cuota 7 duplicada", "11500.00", LocalDate.of(2026, 7, 14), "Duplicado");
        pending(member, person, 2026, 8, "Cuota 8", "11500.00", null);

        String first = staff.get(historyUrl(member)).body();
        String second = staff.get(historyUrl(member) + "?page=1").body();

        assertThat((List<Object>) JsonPath.read(first, "$.items")).hasSize(5);
        assertThat(((Number) JsonPath.read(first, "$.page")).intValue()).isZero();
        assertThat(((Number) JsonPath.read(first, "$.size")).intValue()).isEqualTo(5);
        assertThat(((Number) JsonPath.read(first, "$.total")).longValue()).isEqualTo(7);
        assertThat((List<Object>) JsonPath.read(second, "$.items")).hasSize(2);
        assertThat((List<String>) JsonPath.read(first, "$.items[*].status")).doesNotContain("PENDING");
        assertThat((List<String>) JsonPath.read(second, "$.items[*].status")).doesNotContain("PENDING");
    }

    @Test
    @DisplayName("Fecha de pago y ver el pago: un pagado trae la fecha en que se pagó y el pago que lo cubrió")
    void fechaYPagoDeUnCargoPagado() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        long id = paid(member, person, 2026, 7, "Cuota julio", "11500.00", LocalDate.of(2026, 8, 5));
        long payment = jdbc.queryForObject("SELECT payment_id FROM charges WHERE id = ?", Long.class, id);

        Map<String, Object> item = JsonPath.read(staff.get(historyUrl(member)).body(), "$.items[0]");

        assertThat(item.get("status")).isEqualTo("PAID");
        assertThat(item.get("paidOn")).isEqualTo("2026-08-05");
        assertThat(((Number) item.get("paymentId")).longValue()).isEqualTo(payment);
        assertThat(item.get("cancelledOn")).isNull();
        assertThat(item.get("cancelledReason")).isNull();
    }

    @Test
    @DisplayName("Motivo de los anulados y sin pago que ver: un anulado trae motivo y fecha, y ningún pago")
    void motivoDeLosAnulados() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        cancelled(member, person, 2026, 4, "Cuota abril", "10900.00", LocalDate.of(2026, 4, 14),
                "Duplicado por error de emisión");

        Map<String, Object> item = JsonPath.read(staff.get(historyUrl(member)).body(), "$.items[0]");

        assertThat(item.get("status")).isEqualTo("CANCELLED");
        assertThat(item.get("cancelledOn")).isEqualTo("2026-04-14");
        assertThat(item.get("cancelledReason")).isEqualTo("Duplicado por error de emisión");
        assertThat(item.get("paymentId")).isNull();
        assertThat(item.get("paidOn")).isNull();
    }

    @Test
    @DisplayName("Orden: el histórico va del período más reciente al más viejo, y se puede invertir")
    void ordenDelHistorico() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        long april = paid(member, person, 2026, 4, "Cuota abril", "10900.00", LocalDate.of(2026, 4, 9));
        long aprilCancelled = cancelled(member, person, 2026, 4, "Cuota abril duplicada", "10900.00",
                LocalDate.of(2026, 4, 14), "Duplicado");
        long july = paid(member, person, 2026, 7, "Cuota julio", "11500.00", LocalDate.of(2026, 8, 5));
        long december = paid(member, person, 2025, 12, "Cuota diciembre", "10000.00", LocalDate.of(2026, 1, 5));

        assertThat((List<Integer>) JsonPath.read(staff.get(historyUrl(member)).body(), "$.items[*].id"))
                .extracting(Integer::longValue).startsWith(july).endsWith(december).contains(april, aprilCancelled);
        assertThat((List<Integer>) JsonPath.read(staff.get(historyUrl(member) + "?direction=asc").body(),
                "$.items[*].id")).extracting(Integer::longValue)
                .containsExactly(december, april, aprilCancelled, july);
    }

    @Test
    @DisplayName("Orden: se ordena todo el histórico, no solo la página")
    void ordenSobreTodoElHistorico() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        long newest = 0;
        for (int month = 12; month >= 1; month--) { // se cargan del más nuevo al más viejo a propósito
            long id = paid(member, person, 2025, month, "Cuota " + month, "10000.00", LocalDate.of(2025, month, 20));
            if (month == 12) {
                newest = id;
            }
        }
        long oldest = jdbc.queryForObject(
                "SELECT c.id FROM charges c JOIN billing_periods p ON p.id = c.billing_period_id "
                        + "WHERE p.month = 1 AND p.year = 2025", Long.class);

        assertThat(((Number) JsonPath.read(staff.get(historyUrl(member)).body(), "$.items[0].id")).longValue())
                .isEqualTo(newest);
        assertThat(((Number) JsonPath.read(staff.get(historyUrl(member) + "?direction=asc").body(), "$.items[0].id"))
                .longValue()).isEqualTo(oldest);
    }

    // ------------------------------------------------------------------
    //  Solo lectura y permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Consultar no modifica: después de consultar, los cargos quedan exactamente igual")
    void consultarNoModifica() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        pending(member, person, 2025, 11, "Cuota noviembre", "11500.00", null);
        paid(member, person, 2026, 7, "Cuota julio", "11500.00", LocalDate.of(2026, 8, 5));
        cancelled(member, person, 2026, 4, "Cuota abril", "10900.00", LocalDate.of(2026, 4, 14), "Duplicado");
        List<Map<String, Object>> before = snapshot();

        staff.get(pendingUrl(member));
        staff.get(historyUrl(member));
        staff.get(historyUrl(member) + "?direction=asc&page=0");

        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede ver los cargos, el administrador sí")
    void soloSecretariaYAdministrador() {
        long person = createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1));
        long member = createMember(person);
        pending(member, person, 2025, 11, "Cuota noviembre", "11500.00", null);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client accountant = loggedIn("contador@gmail.com");

        Errors.verify(accountant.get(pendingUrl(member)), 403, "FORBIDDEN");
        Errors.verify(accountant.get(historyUrl(member)), 403, "FORBIDDEN");
        HttpResponse<String> admin = loggedIn("admin@gmail.com").get(pendingUrl(member));
        assertThat(admin.statusCode()).isEqualTo(200);
        assertThat((List<Object>) JsonPath.read(admin.body(), "$.items")).hasSize(1);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Parámetros inválidos: un sentido de orden o una página que no existen responden VALIDATION_ERROR")
    void parametrosInvalidos() {
        long member = createMember(createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1)));

        HttpResponse<String> direction = staff.get(historyUrl(member) + "?direction=sideways");
        Errors.verify(direction, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(direction.body(), "$.details.fields")).contains("direction");
        HttpResponse<String> page = staff.get(historyUrl(member) + "?page=-1");
        Errors.verify(page, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(page.body(), "$.details.fields")).contains("page");
    }

    @Test
    @DisplayName("Socio inexistente: los dos endpoints responden 404 MEMBER_NOT_FOUND")
    void socioInexistente() {
        Errors.verify(staff.get(pendingUrl(9999)), 404, "MEMBER_NOT_FOUND");
        Errors.verify(staff.get(historyUrl(9999)), 404, "MEMBER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: los dos endpoints responden 401 UNAUTHENTICATED")
    void sinSesion() {
        long member = createMember(createPerson("Marcelo", "Sosa", LocalDate.of(1975, 1, 1)));
        Client anonymous = new Client(port);

        Errors.verify(anonymous.get(pendingUrl(member)), 401, "UNAUTHENTICATED");
        Errors.verify(anonymous.get(historyUrl(member)), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String pendingUrl(long memberId) {
        return "/api/members/" + memberId + "/charges/pending";
    }

    private static String historyUrl(long memberId) {
        return "/api/members/" + memberId + "/charges/history";
    }

    private Map<String, Object> byId(List<Map<String, Object>> list, long id) {
        List<Map<String, Object>> found = list.stream().filter(e -> ((Number) e.get("id")).longValue() == id).toList();
        assertThat(found).as("el cargo %d en la respuesta", id).hasSize(1);
        return found.get(0);
    }

    private List<Map<String, Object>> snapshot() {
        return jdbc.queryForList("SELECT * FROM charges ORDER BY id");
    }

    private long createPerson(String firstName, String lastName, LocalDate birthDate) {
        return jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date) VALUES (?, ?, ?) RETURNING id",
                Long.class, firstName, lastName, Date.valueOf(birthDate));
    }

    private long createMember(long personId) {
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2016-04-03') RETURNING id",
                Long.class, personId, nextMemberNumber++, category);
    }

    private void guardian(long memberId, long personId, String relationship, boolean primary) {
        jdbc.update("INSERT INTO member_guardians (member_id, guardian_person_id, relationship, is_primary) "
                + "VALUES (?, ?, ?, ?)", memberId, personId, relationship, primary);
    }

    /** El período (año, mes) con vencimiento el día 10 de ese mes. */
    private long period(int year, int month) {
        return periods.computeIfAbsent(year + "-" + month, key -> jdbc.queryForObject(
                "INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) RETURNING id",
                Long.class, year, month, Date.valueOf(LocalDate.of(year, month, 10))));
    }

    /** Un cargo de tipo OTHER: así un socio puede tener varios en el mismo período. */
    private long charge(long memberId, long billedTo, int year, int month, String description, String amount,
            LocalDate dueDate) {
        return jdbc.queryForObject(
                "INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, concept_id, "
                        + "description, amount, income_account_id, due_date) "
                        + "VALUES (?, ?, ?, 'OTHER', ?, ?, ?, ?, ?) RETURNING id",
                Long.class, period(year, month), memberId, billedTo, concept, description, new BigDecimal(amount),
                account, dueDate == null ? null : Date.valueOf(dueDate));
    }

    private long pending(long memberId, long billedTo, int year, int month, String description, String amount,
            LocalDate dueDate) {
        return charge(memberId, billedTo, year, month, description, amount, dueDate);
    }

    private long paid(long memberId, long billedTo, int year, int month, String description, String amount,
            LocalDate paidOn) {
        long id = charge(memberId, billedTo, year, month, description, amount, null);
        long payment = jdbc.queryForObject(
                "INSERT INTO payments (receipt_number, payer_person_id, payment_method_id, financial_account_id, "
                        + "paid_on, total_amount) VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
                Long.class, String.format("0001-%08d", nextReceipt++), billedTo, paymentMethod, financialAccount,
                Date.valueOf(paidOn), new BigDecimal(amount));
        jdbc.update("UPDATE charges SET status = 'PAID', payment_id = ? WHERE id = ?", payment, id);
        return id;
    }

    private long cancelled(long memberId, long billedTo, int year, int month, String description, String amount,
            LocalDate cancelledOn, String reason) {
        long id = charge(memberId, billedTo, year, month, description, amount, null);
        jdbc.update("UPDATE charges SET status = 'CANCELLED', cancelled_on = ?, cancelled_reason = ? WHERE id = ?",
                Date.valueOf(cancelledOn), reason, id);
        return id;
    }
}
