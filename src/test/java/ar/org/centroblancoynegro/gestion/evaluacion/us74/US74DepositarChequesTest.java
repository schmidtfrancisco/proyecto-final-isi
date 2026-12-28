package ar.org.centroblancoynegro.gestion.evaluacion.us74;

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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-74 · Depositar un cheque de cartera.
 *
 * Son de caja negra: los cheques (y los cobros o ingresos por los que entraron)
 * se cargan con SQL directo, el depósito se pide por HTTP y después se mira la
 * base para confirmar qué quedó guardado.
 *
 * Datos base: la cartera de cheques, dos bancos (Nación y Provincia) y la Caja;
 * el medio de pago Cheque; la socia Juana Peralta, que paga los cobros.
 *
 * El total a depositar, los cheques que muestra el modal, las cuentas que se
 * ofrecen, la fecha propuesta, el aviso del cheque no vencido y lo que se ve
 * después de depositar van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-74 · Depositar un cheque de cartera")
class US74DepositarChequesTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/check-deposits";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long wallet;

    long bank;

    long otherBank;

    long cashBox;

    long cheque;

    long incomeAccount;

    long peralta;

    int nextReceipt;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas.
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, financial_accounts, payment_methods, payments, "
                + "cash_transactions, account_transfers, checks, accounting_periods RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = jdbc.queryForObject("SELECT id FROM users WHERE email = 'secretaria@gmail.com'", Long.class);
        staff = loggedIn("secretaria@gmail.com");

        long asset = account("1.1.1.01.001", "Disponibilidades", "ASSET");
        wallet = financialAccount("CARTERA", "Cheques en cartera", "CHECKS", asset);
        bank = financialAccount("BNA", "Banco Nación", "BANK", asset);
        otherBank = financialAccount("BPBA", "Banco Provincia", "BANK", asset);
        cashBox = financialAccount("CAJA", "Caja", "CASH", asset);
        incomeAccount = account("4.1.9.01.001", "Ingresos varios", "INCOME");
        cheque = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, is_active) "
                + "VALUES ('CHECK', 'Cheque', 'CHECKS', true) RETURNING id", Long.class);
        peralta = jdbc.queryForObject("INSERT INTO people (first_name, last_name, document_number) "
                + "VALUES ('Juana', 'Peralta', '30111222') RETURNING id", Long.class);
        nextReceipt = 1;
    }

    // ------------------------------------------------------------------
    //  Depósito válido
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Depósito de un cheque: queda depositado y se registra una transferencia de la cartera al banco por su importe")
    void depositoDeUnCheque() {
        long check = fromPayment("4521", "Banco Nación", "8500.50", today.minusDays(5));

        HttpResponse<String> response = deposit(staff, bank, today, check);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(status(check)).isEqualTo("DEPOSITED");
        Map<String, Object> transfer = transferOf(check);
        assertThat(((Number) transfer.get("from_financial_account_id")).longValue()).isEqualTo(wallet);
        assertThat(((Number) transfer.get("to_financial_account_id")).longValue()).isEqualTo(bank);
        assertThat((BigDecimal) transfer.get("amount")).isEqualByComparingTo("8500.50");
        assertThat(transfer.get("transfer_date").toString()).isEqualTo(today.toString());
        assertThat(transfer.get("status")).isEqualTo("ACTIVE");
        assertThat(((Number) transfer.get("created_by_user_id")).longValue()).isEqualTo(staffUser);
        assertThat(transferCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Depósito de varios cheques: una transferencia por cheque, cada una por su importe y ligada a su cheque")
    void depositoDeVariosCheques() {
        long first = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));
        long second = fromPayment("3390", "Banco Provincia", "4300", today.minusDays(4));
        long third = fromIncome("6128", "Banco Credicoop", "18000", today.minusDays(3));

        HttpResponse<String> response = deposit(staff, otherBank, today.minusDays(1), first, second, third);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(transferCount()).isEqualTo(3);
        List<Long> transfers = LongStream.of(first, second, third).mapToObj(this::depositTransferId).toList();
        assertThat(transfers).doesNotContainNull().doesNotHaveDuplicates();
        assertThat((BigDecimal) transferOf(first).get("amount")).isEqualByComparingTo("8500");
        assertThat((BigDecimal) transferOf(second).get("amount")).isEqualByComparingTo("4300");
        assertThat((BigDecimal) transferOf(third).get("amount")).isEqualByComparingTo("18000");
        for (long check : List.of(first, second, third)) {
            assertThat(status(check)).isEqualTo("DEPOSITED");
            assertThat(((Number) transferOf(check).get("to_financial_account_id")).longValue()).isEqualTo(otherBank);
            assertThat(transferOf(check).get("transfer_date").toString()).isEqualTo(today.minusDays(1).toString());
        }
    }

    @Test
    @DisplayName("Datos obligatorios: sin cheques, sin cuenta o sin fecha responde VALIDATION_ERROR en ese campo y no deposita nada")
    void datosObligatorios() {
        long check = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));

        HttpResponse<String> noChecks = staff.post(URL, "{\"toAccountId\": " + bank + ", \"date\": \"" + today + "\"}");
        Errors.verify(noChecks, 400, "VALIDATION_ERROR");
        assertThat(fields(noChecks)).contains("checkIds");

        HttpResponse<String> emptyChecks = staff.post(URL, "{\"checkIds\": [], \"toAccountId\": " + bank
                + ", \"date\": \"" + today + "\"}");
        Errors.verify(emptyChecks, 400, "VALIDATION_ERROR");
        assertThat(fields(emptyChecks)).contains("checkIds");

        HttpResponse<String> noAccount = staff.post(URL, "{\"checkIds\": [" + check + "], \"date\": \"" + today + "\"}");
        Errors.verify(noAccount, 400, "VALIDATION_ERROR");
        assertThat(fields(noAccount)).contains("toAccountId");

        HttpResponse<String> noDate = staff.post(URL, "{\"checkIds\": [" + check + "], \"toAccountId\": " + bank + "}");
        Errors.verify(noDate, 400, "VALIDATION_ERROR");
        assertThat(fields(noDate)).contains("date");

        assertThat(status(check)).isEqualTo("IN_PORTFOLIO");
        assertThat(transferCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Qué se puede elegir
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cheque fuera de cartera al confirmar: responde CHECK_NOT_IN_PORTFOLIO con ese cheque y su estado, y no deposita nada")
    void chequeFueraDeCarteraAlConfirmar() {
        long inPortfolio = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));
        long alreadyDeposited = fromPayment("3390", "Banco Provincia", "4300", today.minusDays(5));
        markDeposited(alreadyDeposited, today.minusDays(2));
        int transfersBefore = transferCount();

        HttpResponse<String> response = deposit(staff, bank, today, inPortfolio, alreadyDeposited);

        Errors.verify(response, 409, "CHECK_NOT_IN_PORTFOLIO");
        List<Map<String, Object>> checks = JsonPath.read(response.body(), "$.details.checks");
        assertThat(checks).hasSize(1);
        assertThat(checks.get(0)).containsEntry("number", "3390").containsEntry("bank", "Banco Provincia")
                .containsEntry("status", "DEPOSITED");
        assertThat(status(inPortfolio)).isEqualTo("IN_PORTFOLIO");
        assertThat(depositTransferId(inPortfolio)).isNull();
        assertThat(transferCount()).isEqualTo(transfersBefore);
    }

    @Test
    @DisplayName("Cuenta que no es banco al confirmar: la caja o la cartera como destino responden VALIDATION_ERROR en toAccountId")
    void cuentaQueNoEsBancoAlConfirmar() {
        long check = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));

        for (long account : List.of(cashBox, wallet)) {
            HttpResponse<String> response = deposit(staff, account, today, check);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).contains("toAccountId");
        }
        assertThat(status(check)).isEqualTo("IN_PORTFOLIO");
        assertThat(transferCount()).isZero();
    }

    @Test
    @DisplayName("Depósito simultáneo: dos personas depositan el mismo cheque a la vez; uno se registra y el otro recibe CHECK_NOT_IN_PORTFOLIO")
    void depositoSimultaneo() throws Exception {
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client admin = loggedIn("admin@gmail.com");
        long check = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<HttpResponse<String>> byStaff = () -> {
                start.await();
                return deposit(staff, bank, today, check);
            };
            Callable<HttpResponse<String>> byAdmin = () -> {
                start.await();
                return deposit(admin, otherBank, today, check);
            };
            Future<HttpResponse<String>> first = pool.submit(byStaff);
            Future<HttpResponse<String>> second = pool.submit(byAdmin);
            start.countDown();
            List<HttpResponse<String>> responses = List.of(first.get(), second.get());

            assertThat(responses.stream().map(HttpResponse::statusCode).collect(Collectors.toList()))
                    .containsExactlyInAnyOrder(201, 409);
            HttpResponse<String> rejected = responses.stream().filter(r -> r.statusCode() == 409).findFirst().get();
            Errors.verify(rejected, 409, "CHECK_NOT_IN_PORTFOLIO");
        } finally {
            pool.shutdownNow();
        }
        assertThat(status(check)).isEqualTo("DEPOSITED");
        assertThat(transferCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Cuenta desactivada al confirmar: responde FINANCIAL_ACCOUNT_INACTIVE con el nombre de la cuenta y no deposita nada")
    void cuentaDesactivadaAlConfirmar() {
        long check = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));
        jdbc.update("UPDATE financial_accounts SET is_active = false WHERE id = ?", otherBank);

        HttpResponse<String> response = deposit(staff, otherBank, today, check);

        Errors.verify(response, 409, "FINANCIAL_ACCOUNT_INACTIVE");
        assertThat((String) JsonPath.read(response.body(), "$.details.name")).isEqualTo("Banco Provincia");
        assertThat(status(check)).isEqualTo("IN_PORTFOLIO");
        assertThat(transferCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Fecha
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Fecha futura: con fecha de mañana responde FUTURE_TRANSACTION_DATE y no deposita nada")
    void fechaFutura() {
        long check = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));

        Errors.verify(deposit(staff, bank, today.plusDays(1), check), 400, "FUTURE_TRANSACTION_DATE");

        assertThat(status(check)).isEqualTo("IN_PORTFOLIO");
        assertThat(transferCount()).isZero();
    }

    @Test
    @DisplayName("Fecha anterior a la entrada del cheque: responde DEPOSIT_BEFORE_CHECK_ENTRY con desde cuándo se puede; el mismo día de la entrada se puede")
    void fechaAnteriorALaEntradaDelCheque() {
        long older = fromPayment("4521", "Banco Nación", "8500", today.minusDays(6));
        long newer = fromIncome("3390", "Banco Provincia", "4300", today.minusDays(3));

        HttpResponse<String> response = deposit(staff, bank, today.minusDays(4), older, newer);

        Errors.verify(response, 409, "DEPOSIT_BEFORE_CHECK_ENTRY");
        assertThat((String) JsonPath.read(response.body(), "$.details.availableFrom"))
                .isEqualTo(today.minusDays(3).toString());
        assertThat(status(older)).isEqualTo("IN_PORTFOLIO");
        assertThat(transferCount()).isZero();

        HttpResponse<String> sameDay = deposit(staff, bank, today.minusDays(3), older, newer);
        assertThat(sameDay.statusCode()).as(sameDay.body()).isEqualTo(201);
    }

    @Test
    @DisplayName("Mes contable cerrado: con fecha de un mes cerrado responde ACCOUNTING_PERIOD_CLOSED con ese año y mes")
    void mesContableCerrado() {
        LocalDate lastMonth = today.minusMonths(1);
        long check = fromPayment("4521", "Banco Nación", "8500", lastMonth.withDayOfMonth(5));
        jdbc.update("INSERT INTO accounting_periods (year, month, is_closed, closed_at) VALUES (?, ?, true, now())",
                lastMonth.getYear(), lastMonth.getMonthValue());

        HttpResponse<String> response = deposit(staff, bank, lastMonth.withDayOfMonth(20), check);

        Errors.verify(response, 409, "ACCOUNTING_PERIOD_CLOSED");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.year")).intValue()).isEqualTo(lastMonth.getYear());
        assertThat(((Number) JsonPath.read(response.body(), "$.details.month")).intValue())
                .isEqualTo(lastMonth.getMonthValue());
        assertThat(status(check)).isEqualTo("IN_PORTFOLIO");
        assertThat(transferCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Atomicidad y lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Depósito parcialmente fallido: si un cheque hace fallar el depósito, no se deposita ninguno ni queda ninguna transferencia")
    void depositoParcialmenteFallido() {
        long first = fromPayment("4521", "Banco Nación", "8500", today.minusDays(8));
        long second = fromPayment("3390", "Banco Provincia", "4300", today.minusDays(8));
        long late = fromIncome("6128", "Banco Credicoop", "18000", today.minusDays(1));

        HttpResponse<String> response = deposit(staff, bank, today.minusDays(5), first, second, late);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(409);
        for (long check : List.of(first, second, late)) {
            assertThat(status(check)).isEqualTo("IN_PORTFOLIO");
            assertThat(depositTransferId(check)).isNull();
        }
        assertThat(transferCount()).isZero();
    }

    @Test
    @DisplayName("No es ingreso ni gasto: depositar no crea ningún gasto, ingreso vario ni cobro")
    void noEsIngresoNiGasto() {
        long fromPayment = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));
        long fromIncome = fromIncome("3390", "Banco Provincia", "4300", today.minusDays(5));
        int transactions = jdbc.queryForObject("SELECT count(*) FROM cash_transactions", Integer.class);
        int payments = jdbc.queryForObject("SELECT count(*) FROM payments", Integer.class);

        HttpResponse<String> response = deposit(staff, bank, today, fromPayment, fromIncome);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cash_transactions", Integer.class)).isEqualTo(transactions);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments", Integer.class)).isEqualTo(payments);
    }

    @Test
    @DisplayName("El movimiento de origen no cambia: el cobro y el ingreso por los que entraron los cheques siguen vigentes y sin cambios")
    void elMovimientoDeOrigenNoCambia() {
        long fromPayment = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));
        long fromIncome = fromIncome("3390", "Banco Provincia", "4300", today.minusDays(5));
        List<Map<String, Object>> payments = jdbc.queryForList("SELECT * FROM payments ORDER BY id");
        List<Map<String, Object>> transactions = jdbc.queryForList("SELECT * FROM cash_transactions ORDER BY id");

        HttpResponse<String> response = deposit(staff, bank, today, fromPayment, fromIncome);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(jdbc.queryForList("SELECT * FROM payments ORDER BY id")).isEqualTo(payments);
        assertThat(jdbc.queryForList("SELECT * FROM cash_transactions ORDER BY id")).isEqualTo(transactions);
        assertThat(jdbc.queryForList("SELECT status::text FROM payments UNION ALL SELECT status::text FROM cash_transactions",
                String.class)).containsOnly("ACTIVE");
    }

    // ------------------------------------------------------------------
    //  Después de depositar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Después de depositar: la respuesta trae la fecha, la cuenta y cada cheque depositado con su transferencia")
    void despuesDeDepositar() {
        long first = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));
        long second = fromPayment("3390", "Banco Provincia", "4300", today.minusDays(5));

        HttpResponse<String> response = deposit(staff, bank, today, first, second);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        String body = response.body();
        assertThat((String) JsonPath.read(body, "$.date")).isEqualTo(today.toString());
        assertThat(((Number) JsonPath.read(body, "$.account.id")).longValue()).isEqualTo(bank);
        assertThat((String) JsonPath.read(body, "$.account.name")).isEqualTo("Banco Nación");
        List<Map<String, Object>> checks = JsonPath.read(body, "$.checks");
        assertThat(checks).hasSize(2);
        for (Map<String, Object> item : checks) {
            long id = ((Number) item.get("id")).longValue();
            assertThat(item.get("status")).isEqualTo("DEPOSITED");
            assertThat(((Number) item.get("transferId")).longValue()).isEqualTo(depositTransferId(id));
        }
        String firstItem = JsonPath.parse(checks.stream()
                .filter(c -> ((Number) c.get("id")).longValue() == first).findFirst().get()).jsonString();
        assertThat((String) JsonPath.read(firstItem, "$.number")).isEqualTo("4521");
        assertThat((String) JsonPath.read(firstItem, "$.bank")).isEqualTo("Banco Nación");
        assertThat(new BigDecimal(JsonPath.read(firstItem, "$.amount").toString())).isEqualByComparingTo("8500");
    }

    @Test
    @DisplayName("Descripción: cada transferencia tiene como descripción el número y el banco de su cheque")
    void descripcion() {
        long first = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));
        long second = fromPayment("3390", "Banco Provincia", "4300", today.minusDays(5));

        HttpResponse<String> response = deposit(staff, bank, today, first, second);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat((String) transferOf(first).get("description")).contains("4521").contains("Banco Nación");
        assertThat((String) transferOf(second).get("description")).contains("3390").contains("Banco Provincia");
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Secretaría, administrador y contador: pueden depositar; portero, profesor, socio y cobrador reciben FORBIDDEN")
    void permisos() {
        int number = 5000;
        for (String role : List.of("ADMIN", "ACCOUNTANT")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            long check = fromPayment(String.valueOf(number++), "Banco Nación", "1000", today.minusDays(5));
            HttpResponse<String> response = deposit(loggedIn(email), bank, today, check);
            assertThat(response.statusCode()).as(role + " " + response.body()).isEqualTo(201);
        }
        long check = fromPayment(String.valueOf(number), "Banco Nación", "1000", today.minusDays(5));
        for (String role : List.of("GATEKEEPER", "TEACHER", "MEMBER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Errors.verify(deposit(loggedIn(email), bank, today, check), 403, "FORBIDDEN");
        }
        assertThat(status(check)).isEqualTo("IN_PORTFOLIO");
        assertThat(transferCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("Cheque inexistente: un id de cheque que no existe responde VALIDATION_ERROR en checkIds")
    void chequeInexistente() {
        Errors.verify(deposit(staff, bank, today, 99999L), 400, "VALIDATION_ERROR");
        assertThat(fields(deposit(staff, bank, today, 99999L))).contains("checkIds");
        assertThat(transferCount()).isZero();
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no deposita nada")
    void sinSesion() {
        long check = fromPayment("4521", "Banco Nación", "8500", today.minusDays(5));

        Errors.verify(deposit(new Client(port), bank, today, check), 401, "UNAUTHENTICATED");

        assertThat(status(check)).isEqualTo("IN_PORTFOLIO");
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static HttpResponse<String> deposit(Client client, long account, LocalDate date, long... checks) {
        String ids = LongStream.of(checks).mapToObj(String::valueOf).collect(Collectors.joining(", "));
        return client.post(URL, "{\"checkIds\": [" + ids + "], \"toAccountId\": " + account + ", \"date\": \""
                + date + "\"}");
    }

    private static List<String> fields(HttpResponse<String> response) {
        return JsonPath.read(response.body(), "$.details.fields");
    }

    private long account(String numberCode, String name, String type) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, ?::account_type, true, true) RETURNING id", Long.class, numberCode, name, type);
    }

    private long financialAccount(String code, String name, String type, long accountId) {
        return jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id, is_active) "
                + "VALUES (?, ?, ?::financial_account_type, ?, true) RETURNING id", Long.class, code, name, type, accountId);
    }

    /** Un cheque en cartera que entró por un cobro de Juana Peralta en esa fecha. */
    private long fromPayment(String number, String bankName, String amount, LocalDate enteredOn) {
        long payment = jdbc.queryForObject("INSERT INTO payments (receipt_number, payer_person_id, payment_method_id, "
                + "financial_account_id, paid_on, total_amount, received_by_user_id) VALUES (?, ?, ?, ?, ?, ?, ?) "
                + "RETURNING id", Long.class, String.format("S-%06d", nextReceipt++), peralta, cheque, wallet,
                Date.valueOf(enteredOn), new BigDecimal(amount), staffUser);
        return jdbc.queryForObject("INSERT INTO checks (direction, check_number, bank_name, amount, issue_date, due_date, "
                + "payment_id, status) VALUES ('RECEIVED', ?, ?, ?, ?, ?, ?, 'IN_PORTFOLIO') RETURNING id", Long.class,
                number, bankName, new BigDecimal(amount), Date.valueOf(enteredOn.minusDays(10)),
                Date.valueOf(enteredOn.plusDays(1)), payment);
    }

    /** Un cheque en cartera que entró por un ingreso vario en esa fecha. */
    private long fromIncome(String number, String bankName, String amount, LocalDate enteredOn) {
        long income = jdbc.queryForObject("INSERT INTO cash_transactions (direction, result_account_id, "
                + "financial_account_id, payment_method_id, transaction_date, description, total_amount, "
                + "third_party_name, created_by_user_id) VALUES ('INCOME', ?, ?, ?, ?, ?, ?, 'Liga Amateur Sur', ?) "
                + "RETURNING id", Long.class, incomeAccount, wallet, cheque, Date.valueOf(enteredOn),
                "Alquiler de cancha", new BigDecimal(amount), staffUser);
        return jdbc.queryForObject("INSERT INTO checks (direction, check_number, bank_name, amount, issue_date, due_date, "
                + "received_cash_transaction_id, status) VALUES ('RECEIVED', ?, ?, ?, ?, ?, ?, 'IN_PORTFOLIO') "
                + "RETURNING id", Long.class, number, bankName, new BigDecimal(amount),
                Date.valueOf(enteredOn.minusDays(10)), Date.valueOf(enteredOn.plusDays(1)), income);
    }

    /** Deja un cheque depositado como lo haría otra persona: con su transferencia al Banco Nación. */
    private void markDeposited(long check, LocalDate on) {
        long transfer = jdbc.queryForObject("INSERT INTO account_transfers (from_financial_account_id, "
                + "to_financial_account_id, transfer_date, amount, description, created_by_user_id) "
                + "SELECT ?, ?, ?, amount, 'Depósito anterior', ? FROM checks WHERE id = ? RETURNING id", Long.class,
                wallet, bank, Date.valueOf(on), staffUser, check);
        jdbc.update("UPDATE checks SET status = 'DEPOSITED', deposit_transfer_id = ? WHERE id = ?", transfer, check);
    }

    private String status(long check) {
        return jdbc.queryForObject("SELECT status::text FROM checks WHERE id = ?", String.class, check);
    }

    private Long depositTransferId(long check) {
        return jdbc.queryForObject("SELECT deposit_transfer_id FROM checks WHERE id = ?", Long.class, check);
    }

    private Map<String, Object> transferOf(long check) {
        return jdbc.queryForMap("SELECT t.* FROM account_transfers t JOIN checks c ON c.deposit_transfer_id = t.id "
                + "WHERE c.id = ?", check);
    }

    private int transferCount() {
        return jdbc.queryForObject("SELECT count(*) FROM account_transfers", Integer.class);
    }
}
