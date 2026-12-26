package ar.org.centroblancoynegro.gestion.evaluacion.us52;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-52 · Anular un cobro.
 *
 * Son de caja negra: los cobros, sus cargos, cheques, recibos por correo y
 * visitas de cobrador se cargan con SQL directo; la anulación se pide por
 * HTTP y después se mira la base para confirmar qué quedó guardado.
 *
 * Datos base: la caja (efectivo) y la cartera de cheques, los socios Juana
 * Peralta y Laura Sosa, y el período del mes en curso.
 *
 * Dónde está la acción, que no se ofrezca para un cobro anulado y la
 * confirmación en pantalla van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-52 · Anular un cobro")
class US52AnularUnCobroTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/payments";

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

    long cashBox;

    long wallet;

    long cash;

    long cheque;

    long category;

    long concept;

    long period;

    long peralta;

    long sosa;

    int nextReceipt;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cobros, cargos, cheques, visitas, correos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billing_periods, "
                + "billable_concepts, payment_methods, financial_accounts, payments, accounting_periods, email_deliveries "
                + "RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = userId("secretaria@gmail.com");
        staff = loggedIn("secretaria@gmail.com");

        incomeAccount = account("4.1.1.01.001", "Cuotas sociales", "INCOME");
        cashBox = financialAccount("CAJA", "Caja", "CASH", account("1.1.1.01.001", "Caja", "ASSET"));
        wallet = financialAccount("CARTERA", "Cheques en cartera", "CHECKS",
                account("1.1.1.03.001", "Valores a depositar", "ASSET"));
        cash = paymentMethod("CASH", "Efectivo", "CASH");
        cheque = paymentMethod("CHECK", "Cheque", "CHECKS");
        category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, incomeAccount);
        concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VARIOS', 'Varios', ?) RETURNING id", Long.class, incomeAccount);
        YearMonth month = YearMonth.from(today);
        period = jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) RETURNING id",
                Long.class, month.getYear(), month.getMonthValue(), Date.valueOf(month.atDay(10)));
        peralta = member("Juana", "Peralta", 5201);
        sosa = member("Laura", "Sosa", 5202);
        nextReceipt = 1;
    }

    // ------------------------------------------------------------------
    //  Anular
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Anulación válida: queda anulado con la fecha de hoy y el motivo, y la respuesta es el cobro anulado")
    void anulacionValida() {
        long id = cashPayment(peralta, "15000");

        HttpResponse<String> response = cancel(staff, id, "Se cargó dos veces");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.id")).longValue()).isEqualTo(id);
        assertThat((String) JsonPath.read(response.body(), "$.status")).isEqualTo("CANCELLED");
        assertThat((String) JsonPath.read(response.body(), "$.cancellation.cancelledOn")).isEqualTo(today.toString());
        assertThat((String) JsonPath.read(response.body(), "$.cancellation.reason")).isEqualTo("Se cargó dos veces");
        Map<String, Object> row = paymentRow(id);
        assertThat(row.get("status")).isEqualTo("CANCELLED");
        assertThat(row.get("cancelled_on").toString()).isEqualTo(today.toString());
        assertThat(row.get("cancelled_reason")).isEqualTo("Se cargó dos veces");
    }

    @Test
    @DisplayName("Motivo obligatorio: sin motivo, vacío, solo espacios o de más de 200 caracteres responde VALIDATION_ERROR en reason")
    void motivoObligatorio() {
        long id = cashPayment(peralta, "15000");

        List<HttpResponse<String>> responses = List.of(staff.post(url(id), "{}"), cancel(staff, id, ""),
                cancel(staff, id, "   "), cancel(staff, id, "x".repeat(201)));

        for (HttpResponse<String> response : responses) {
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(JsonPath.<List<String>>read(response.body(), "$.details.fields")).contains("reason");
        }
        assertThat(paymentRow(id).get("status")).isEqualTo("ACTIVE");
        assertThat(chargeStatuses(id)).containsOnly("PAID");
    }

    @Test
    @DisplayName("Confirmación explícita: el detalle del cobro trae recibo, a nombre de quién, fecha, total y los cargos que cubre")
    void confirmacionExplicita() {
        long id = cashPayment(peralta, "15000", "3500");

        HttpResponse<String> detail = staff.get(URL + "/" + id);

        assertThat(detail.statusCode()).as(detail.body()).isEqualTo(200);
        assertThat((String) JsonPath.read(detail.body(), "$.receiptNumber")).isEqualTo("S-000001");
        assertThat(((Number) JsonPath.read(detail.body(), "$.payer.id")).longValue()).isEqualTo(personOf(peralta));
        assertThat((String) JsonPath.read(detail.body(), "$.paidOn")).isEqualTo(today.toString());
        assertThat(new BigDecimal(JsonPath.read(detail.body(), "$.total").toString())).isEqualByComparingTo("18500");
        assertThat(JsonPath.<List<Object>>read(detail.body(), "$.charges")).hasSize(2);
    }

    @Test
    @DisplayName("Cobro ya anulado: anularlo de nuevo responde PAYMENT_ALREADY_CANCELLED y conserva la primera anulación")
    void cobroYaAnulado() {
        long id = cashPayment(peralta, "15000");
        assertThat(cancel(staff, id, "Primer motivo").statusCode()).isEqualTo(200);

        Errors.verify(cancel(staff, id, "Segundo motivo"), 409, "PAYMENT_ALREADY_CANCELLED");

        assertThat(paymentRow(id).get("cancelled_reason")).isEqualTo("Primer motivo");
    }

    @Test
    @DisplayName("Anulado mientras tanto: si otra persona lo anuló antes de confirmar, responde PAYMENT_ALREADY_CANCELLED")
    void anuladoMientrasTanto() {
        long id = cashPayment(peralta, "15000");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        long admin = userId("admin@gmail.com");
        jdbc.update("UPDATE payments SET status = 'CANCELLED', cancelled_on = ?, cancelled_reason = 'Lo anuló otra persona', "
                + "cancelled_by_user_id = ? WHERE id = ?", Date.valueOf(today), admin, id);

        Errors.verify(cancel(staff, id, "Error de carga"), 409, "PAYMENT_ALREADY_CANCELLED");

        Map<String, Object> row = paymentRow(id);
        assertThat(row.get("cancelled_reason")).isEqualTo("Lo anuló otra persona");
        assertThat(((Number) row.get("cancelled_by_user_id")).longValue()).isEqualTo(admin);
    }

    @Test
    @DisplayName("Mes contable cerrado: un cobro de un mes cerrado responde ACCOUNTING_PERIOD_CLOSED con el año y el mes del cobro")
    void mesContableCerrado() {
        LocalDate paidOn = today.minusMonths(1).withDayOfMonth(15);
        long id = payment(personOf(peralta), cash, cashBox, paidOn, "15000");
        charge(peralta, "15000", id);
        jdbc.update("INSERT INTO accounting_periods (year, month, is_closed, closed_at) VALUES (?, ?, true, now())",
                paidOn.getYear(), paidOn.getMonthValue());

        HttpResponse<String> response = cancel(staff, id, "Error de carga");

        Errors.verify(response, 409, "ACCOUNTING_PERIOD_CLOSED");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.year")).intValue()).isEqualTo(paidOn.getYear());
        assertThat(((Number) JsonPath.read(response.body(), "$.details.month")).intValue())
                .isEqualTo(paidOn.getMonthValue());
        assertThat(paymentRow(id).get("status")).isEqualTo("ACTIVE");
        assertThat(chargeStatuses(id)).containsOnly("PAID");
    }

    @Test
    @DisplayName("Quién lo anuló: queda registrado el usuario que anuló, también si es el administrador")
    void quienLoAnulo() {
        long first = cashPayment(peralta, "15000");
        long second = cashPayment(sosa, "15000");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        long admin = userId("admin@gmail.com");

        HttpResponse<String> byStaff = cancel(staff, first, "Error de carga");
        HttpResponse<String> byAdmin = cancel(loggedIn("admin@gmail.com"), second, "Error de carga");

        assertThat(((Number) JsonPath.read(byStaff.body(), "$.cancellation.cancelledBy.id")).longValue())
                .isEqualTo(staffUser);
        assertThat(((Number) paymentRow(first).get("cancelled_by_user_id")).longValue()).isEqualTo(staffUser);
        assertThat(byAdmin.statusCode()).as(byAdmin.body()).isEqualTo(200);
        assertThat(((Number) paymentRow(second).get("cancelled_by_user_id")).longValue()).isEqualTo(admin);
    }

    // ------------------------------------------------------------------
    //  Cargos asociados
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Vuelven a pendiente: los tres cargos del cobro quedan pendientes y sin cobro")
    void vuelvenAPendiente() {
        long id = cashPayment(peralta, "15000", "3500", "9000");
        List<Long> charges = chargeIds(id);

        cancel(staff, id, "Error de carga");

        for (long charge : charges) {
            Map<String, Object> row = chargeRow(charge);
            assertThat(row.get("status")).as("cargo %d", charge).isEqualTo("PENDING");
            assertThat(row.get("payment_id")).as("cargo %d", charge).isNull();
        }
    }

    @Test
    @DisplayName("Cargos que cubría: queda registrado qué cargos cubría y por qué importe; el detalle del anulado los sigue mostrando")
    void cargosQueCubria() {
        long id = cashPayment(peralta, "15000", "3500");
        List<Long> charges = chargeIds(id);

        HttpResponse<String> response = cancel(staff, id, "Error de carga");
        HttpResponse<String> detail = staff.get(URL + "/" + id);

        assertThat(JsonPath.<List<Number>>read(response.body(), "$.charges[*].id").stream().map(Number::longValue))
                .containsExactlyInAnyOrderElementsOf(charges);
        assertThat(JsonPath.<List<Number>>read(detail.body(), "$.charges[*].id").stream().map(Number::longValue))
                .containsExactlyInAnyOrderElementsOf(charges);
        assertThat(JsonPath.<List<Object>>read(detail.body(), "$.charges[*].amount").stream()
                .map(value -> new BigDecimal(value.toString()).stripTrailingZeros()))
                .containsExactlyInAnyOrder(new BigDecimal("15000").stripTrailingZeros(),
                        new BigDecimal("3500").stripTrailingZeros());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cancelled_payment_charges WHERE payment_id = ?",
                Integer.class, id)).isEqualTo(2);
    }

    @Test
    @DisplayName("Recibo sin enviar: el recibo pendiente del cobro deja de estar pendiente; los de otros cobros no cambian")
    void reciboSinEnviar() {
        long id = cashPayment(peralta, "15000");
        long other = cashPayment(sosa, "15000");
        long mail = receiptMail(id);
        long otherMail = receiptMail(other);

        cancel(staff, id, "Error de carga");

        Map<String, Object> row = jdbc.queryForMap("SELECT status::text AS status, last_error, sent_at "
                + "FROM email_deliveries WHERE id = ?", mail);
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("last_error")).isNotNull();
        assertThat(row.get("sent_at")).isNull();
        assertThat(jdbc.queryForObject("SELECT status::text FROM email_deliveries WHERE id = ?", String.class, otherMail))
                .isEqualTo("PENDING");
    }

    @Test
    @DisplayName("Varios socios: vuelven a pendiente los cargos de los dos socios")
    void variosSocios() {
        long id = payment(personOf(peralta), cash, cashBox, today, "30000");
        long first = charge(peralta, "15000", id);
        long second = charge(sosa, "15000", id);

        cancel(staff, id, "Error de carga");

        assertThat(chargeRow(first).get("status")).isEqualTo("PENDING");
        assertThat(chargeRow(second).get("status")).isEqualTo("PENDING");
    }

    // ------------------------------------------------------------------
    //  Cobros con cheque
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cheques en cartera: los cheques del cobro quedan sin efecto")
    void chequesEnCartera() {
        long id = payment(personOf(peralta), cheque, wallet, today, "30000");
        charge(peralta, "30000", id);
        long first = check(id, "4417823", "18000", "IN_PORTFOLIO");
        long second = check(id, "4417824", "12000", "IN_PORTFOLIO");

        HttpResponse<String> response = cancel(staff, id, "Error de carga");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(checkStatus(first)).isEqualTo("CANCELLED");
        assertThat(checkStatus(second)).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("Cheque que ya salió de cartera: responde CHECK_NOT_IN_PORTFOLIO con el cheque y su estado, y no cambia nada")
    void chequeQueYaSalioDeCartera() {
        long id = payment(personOf(peralta), cheque, wallet, today, "30000");
        charge(peralta, "30000", id);
        long deposited = check(id, "4417823", "18000", "DEPOSITED");
        long inPortfolio = check(id, "4417824", "12000", "IN_PORTFOLIO");

        HttpResponse<String> response = cancel(staff, id, "Error de carga");

        Errors.verify(response, 409, "CHECK_NOT_IN_PORTFOLIO");
        assertThat(JsonPath.<List<String>>read(response.body(), "$.details.checks[*].number")).containsExactly("4417823");
        assertThat(JsonPath.<List<String>>read(response.body(), "$.details.checks[*].status"))
                .containsExactly("DEPOSITED");
        assertThat(paymentRow(id).get("status")).isEqualTo("ACTIVE");
        assertThat(chargeStatuses(id)).containsOnly("PAID");
        assertThat(checkStatus(deposited)).isEqualTo("DEPOSITED");
        assertThat(checkStatus(inPortfolio)).isEqualTo("IN_PORTFOLIO");
    }

    // ------------------------------------------------------------------
    //  Cobros de un cobrador
    // ------------------------------------------------------------------

    @Test
    @DisplayName("La visita vuelve a pendiente: sin resultado, sin fecha de visita y sin cobro")
    void laVisitaVuelveAPendiente() {
        long id = cashPayment(peralta, "15000");
        long visit = collectedVisit(peralta, id, null);

        cancel(staff, id, "El cobrador cargó mal");

        Map<String, Object> row = visitRow(visit);
        assertThat(row.get("result")).isEqualTo("PENDING");
        assertThat(row.get("visited_on")).isNull();
        assertThat(row.get("payment_id")).isNull();
    }

    @Test
    @DisplayName("Se puede volver a visitar: en el seguimiento de cobradores la visita figura pendiente y sin cobro")
    void sePuedeVolverAVisitar() {
        long id = cashPayment(peralta, "15000");
        long visit = collectedVisit(peralta, id, null);

        cancel(staff, id, "El cobrador cargó mal");
        HttpResponse<String> followUp = staff.get("/api/collection-follow-up/visits?month=" + YearMonth.from(today));

        assertThat(followUp.statusCode()).as(followUp.body()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(followUp.body(), "$.items[?(@.id == " + visit + ")].result"))
                .containsExactly("PENDING");
        assertThat(JsonPath.<List<Object>>read(followUp.body(), "$.items[?(@.id == " + visit + ")].payment"))
                .containsOnlyNulls();
    }

    @Test
    @DisplayName("La nota se conserva: la nota de la visita sigue ahí después de anular")
    void laNotaSeConserva() {
        long id = cashPayment(peralta, "15000");
        long visit = collectedVisit(peralta, id, "Pagó la madre en la puerta");

        cancel(staff, id, "El cobrador cargó mal");

        assertThat(visitRow(visit).get("visit_notes")).isEqualTo("Pagó la madre en la puerta");
    }

    // ------------------------------------------------------------------
    //  Lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Importes intactos: los cargos conservan importe, concepto, período y descripción aunque el precio haya cambiado")
    void importesIntactos() {
        long id = cashPayment(peralta, "15000");
        long charge = chargeIds(id).get(0);
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) VALUES (?, 99000, ?)", concept,
                Date.valueOf(today));
        Map<String, Object> before = chargeRow(charge);

        cancel(staff, id, "Error de carga");

        Map<String, Object> after = chargeRow(charge);
        for (String column : List.of("amount", "concept_id", "billing_period_id", "description", "member_id",
                "billed_to_person_id", "income_account_id")) {
            assertThat(after.get(column)).as(column).isEqualTo(before.get(column));
        }
    }

    @Test
    @DisplayName("Los cargos no se anulan: quedan pendientes, no anulados")
    void losCargosNoSeAnulan() {
        long id = cashPayment(peralta, "15000", "3500");

        cancel(staff, id, "Error de carga");

        assertThat(jdbc.queryForList("SELECT status::text FROM charges", String.class)).containsOnly("PENDING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM charges WHERE cancelled_on IS NOT NULL", Integer.class))
                .isZero();
    }

    @Test
    @DisplayName("Sin devolución: no se registra ningún egreso ni ningún otro cobro")
    void sinDevolucion() {
        long id = cashPayment(peralta, "15000");

        cancel(staff, id, "Error de carga");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM cash_transactions", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("Los otros cobros: el otro cobro del socio y sus cargos no cambian")
    void losOtrosCobros() {
        long cancelled = cashPayment(peralta, "15000");
        long kept = cashPayment(peralta, "9000");

        cancel(staff, cancelled, "Error de carga");

        assertThat(paymentRow(kept).get("status")).isEqualTo("ACTIVE");
        assertThat(chargeStatuses(kept)).containsOnly("PAID");
    }

    @Test
    @DisplayName("La asignación no se borra: el socio sigue asignado al mismo cobrador en el mismo período")
    void laAsignacionNoSeBorra() {
        long id = cashPayment(peralta, "15000");
        long visit = collectedVisit(peralta, id, null);
        Map<String, Object> before = visitRow(visit);

        cancel(staff, id, "El cobrador cargó mal");

        Map<String, Object> after = visitRow(visit);
        assertThat(after.get("collector_id")).isEqualTo(before.get("collector_id"));
        assertThat(after.get("member_id")).isEqualTo(before.get("member_id"));
        assertThat(after.get("billing_period_id")).isEqualTo(before.get("billing_period_id"));
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Secretaría y administrador: contador, portero y cobrador reciben FORBIDDEN y el cobro sigue vigente")
    void permisos() {
        long id = cashPayment(peralta, "15000");
        for (String role : List.of("ACCOUNTANT", "GATEKEEPER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Errors.verify(cancel(loggedIn(email), id, "Error de carga"), 403, "FORBIDDEN");
        }
        assertThat(paymentRow(id).get("status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("Cobro inexistente: responde PAYMENT_NOT_FOUND")
    void cobroInexistente() {
        Errors.verify(cancel(staff, 99999, "Error de carga"), 404, "PAYMENT_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y el cobro sigue vigente")
    void sinSesion() {
        long id = cashPayment(peralta, "15000");

        Errors.verify(cancel(new Client(port), id, "Error de carga"), 401, "UNAUTHENTICATED");
        assertThat(paymentRow(id).get("status")).isEqualTo("ACTIVE");
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static String url(long paymentId) {
        return URL + "/" + paymentId + "/cancel";
    }

    private static HttpResponse<String> cancel(Client client, long paymentId, String reason) {
        return client.post(url(paymentId), "{\"reason\": \"" + reason + "\"}");
    }

    private long userId(String email) {
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private long account(String numberCode, String name, String type) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, ?::account_type, true, true) RETURNING id", Long.class, numberCode, name, type);
    }

    private long financialAccount(String code, String name, String type, long accountId) {
        return jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id, is_active) "
                + "VALUES (?, ?, ?::financial_account_type, ?, true) RETURNING id", Long.class, code, name, type, accountId);
    }

    private long paymentMethod(String code, String name, String accountType) {
        return jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, is_active) "
                + "VALUES (?, ?, ?::financial_account_type, true) RETURNING id", Long.class, code, name, accountType);
    }

    private long member(String firstName, String lastName, int number) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, email, birth_date) "
                + "VALUES (?, ?, ?, DATE '1985-04-10') RETURNING id", Long.class, firstName, lastName,
                firstName.toLowerCase() + "@correo.com");
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person, number, category);
    }

    private long personOf(long memberId) {
        return jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
    }

    /** Un cobro en efectivo de hoy, pagado por el socio, con un cargo por cada importe. */
    private long cashPayment(long memberId, String... amounts) {
        BigDecimal total = BigDecimal.ZERO;
        for (String amount : amounts) {
            total = total.add(new BigDecimal(amount));
        }
        long id = payment(personOf(memberId), cash, cashBox, today, total.toPlainString());
        for (String amount : amounts) {
            charge(memberId, amount, id);
        }
        return id;
    }

    private long payment(long payer, long method, long financial, LocalDate paidOn, String total) {
        return jdbc.queryForObject("INSERT INTO payments (receipt_number, payer_person_id, payment_method_id, "
                + "financial_account_id, paid_on, total_amount, received_by_user_id) VALUES (?, ?, ?, ?, ?, ?, ?) "
                + "RETURNING id", Long.class, String.format("S-%06d", nextReceipt++), payer, method, financial,
                Date.valueOf(paidOn), new BigDecimal(total), staffUser);
    }

    private long charge(long memberId, String amount, long paymentId) {
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "concept_id, description, amount, income_account_id, status, payment_id) "
                + "VALUES (?, ?, ?, 'OTHER', ?, 'Cuota del mes', ?, ?, 'PAID', ?) RETURNING id", Long.class, period,
                memberId, personOf(memberId), concept, new BigDecimal(amount), incomeAccount, paymentId);
    }

    /** Un cheque recibido en el cobro; si está depositado, con la transferencia del depósito que exige la base. */
    private long check(long paymentId, String number, String amount, String status) {
        Long deposit = "DEPOSITED".equals(status)
                ? jdbc.queryForObject("INSERT INTO account_transfers (from_financial_account_id, to_financial_account_id, "
                        + "transfer_date, amount, created_by_user_id) VALUES (?, ?, ?, ?, ?) RETURNING id", Long.class,
                        wallet, cashBox, Date.valueOf(today), new BigDecimal(amount), staffUser)
                : null;
        return jdbc.queryForObject("INSERT INTO checks (direction, check_number, bank_name, amount, issue_date, due_date, "
                + "payment_id, deposit_transfer_id, status) VALUES ('RECEIVED', ?, 'Banco Nación', ?, ?, ?, ?, ?, "
                + "?::check_status) RETURNING id", Long.class, number, new BigDecimal(amount), Date.valueOf(today),
                Date.valueOf(today.plusDays(20)), paymentId, deposit, status);
    }

    private long receiptMail(long paymentId) {
        return jdbc.queryForObject("INSERT INTO email_deliveries (to_address, subject, template, payment_id) "
                + "VALUES ('socio@correo.com', 'Recibo', 'RECEIPT', ?) RETURNING id", Long.class, paymentId);
    }

    /** Una visita del mes en curso, cobrada con ese cobro por un cobrador nuevo. */
    private long collectedVisit(long memberId, long paymentId, String notes) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES ('Mario', 'Cobrador') "
                + "RETURNING id", Long.class);
        long collector = jdbc.queryForObject("INSERT INTO collectors (person_id, financial_account_id) VALUES (?, ?) "
                + "RETURNING id", Long.class, person, cashBox);
        return jdbc.queryForObject("INSERT INTO collection_assignments (collector_id, member_id, billing_period_id, "
                + "result, visit_notes, visited_on, payment_id) VALUES (?, ?, ?, 'COLLECTED', ?, ?, ?) RETURNING id",
                Long.class, collector, memberId, period, notes, Date.valueOf(today), paymentId);
    }

    private Map<String, Object> paymentRow(long id) {
        return jdbc.queryForMap("SELECT p.*, p.status::text AS status FROM payments p WHERE id = ?", id);
    }

    private Map<String, Object> chargeRow(long id) {
        return jdbc.queryForMap("SELECT c.*, c.status::text AS status FROM charges c WHERE id = ?", id);
    }

    private Map<String, Object> visitRow(long id) {
        return jdbc.queryForMap("SELECT ca.*, ca.result::text AS result FROM collection_assignments ca WHERE id = ?", id);
    }

    /** Los cargos que cubre o cubría el cobro: los pagados por él y los guardados al anularlo. */
    private List<Long> chargeIds(long paymentId) {
        return jdbc.queryForList("SELECT id FROM charges WHERE payment_id = ? ORDER BY id", Long.class, paymentId);
    }

    private List<String> chargeStatuses(long paymentId) {
        return jdbc.queryForList("SELECT status::text FROM charges WHERE payment_id = ?", String.class, paymentId);
    }

    private String checkStatus(long id) {
        return jdbc.queryForObject("SELECT status::text FROM checks WHERE id = ?", String.class, id);
    }
}
