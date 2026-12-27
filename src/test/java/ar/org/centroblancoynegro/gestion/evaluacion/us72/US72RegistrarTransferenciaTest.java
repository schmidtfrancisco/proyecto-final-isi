package ar.org.centroblancoynegro.gestion.evaluacion.us72;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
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
 * Tests ocultos de la US-72 · Registrar una transferencia entre cuentas propias.
 *
 * Son de caja negra: las cuentas se cargan con SQL directo, la transferencia
 * se pide por HTTP y después se mira la base para confirmar qué quedó guardado.
 *
 * Datos base: Caja (efectivo), Banco Nación (banco), Mercado Pago (billetera),
 * la cuenta a rendir de un cobrador y la cartera de cheques.
 *
 * Dónde está la acción, la fecha propuesta, las opciones de cada lista, el
 * saldo de la cuenta de origen y su advertencia van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-72 · Registrar una transferencia entre cuentas propias")
class US72RegistrarTransferenciaTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/account-transfers";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long cashBox;

    long bank;

    long virtualWallet;

    long toSettle;

    long checks;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (transferencias, movimientos, cobros, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, financial_accounts, payment_methods, payments, "
                + "cash_transactions, account_transfers, accounting_periods RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = userId("secretaria@gmail.com");
        staff = loggedIn("secretaria@gmail.com");

        cashBox = financialAccount("CAJA", "Caja", "CASH", "1.1.1.01.001");
        bank = financialAccount("BNA", "Banco Nación", "BANK", "1.1.1.02.001");
        virtualWallet = financialAccount("MP", "Mercado Pago", "WALLET", "1.1.1.02.002");
        toSettle = financialAccount("RENDIR-MARIO", "Cobranza a rendir · Mario", "TO_SETTLE", "1.1.1.04.001");
        checks = financialAccount("CARTERA", "Cheques en cartera", "CHECKS", "1.1.1.03.001");
    }

    // ------------------------------------------------------------------
    //  Registro válido
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Transferencia válida: queda guardada con fecha, importe, origen, destino y descripción, vigente y con quién la registró")
    void transferenciaValida() {
        HttpResponse<String> response = transfer(staff, today, "20000", cashBox, bank, "\"Depósito de la recaudación\"");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        Map<String, Object> row = transferRow(id);
        assertThat(row.get("transfer_date").toString()).isEqualTo(today.toString());
        assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo("20000");
        assertThat(((Number) row.get("from_financial_account_id")).longValue()).isEqualTo(cashBox);
        assertThat(((Number) row.get("to_financial_account_id")).longValue()).isEqualTo(bank);
        assertThat(row.get("description")).isEqualTo("Depósito de la recaudación");
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(((Number) row.get("created_by_user_id")).longValue()).isEqualTo(staffUser);
        assertThat(transferCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Descripción opcional: sin descripción o en blanco se registra; con 200 caracteres se registra; con 201 responde VALIDATION_ERROR en description")
    void descripcionOpcional() {
        HttpResponse<String> without = transfer(staff, today, "1000", cashBox, bank, null);
        assertThat(without.statusCode()).as(without.body()).isEqualTo(201);
        assertThat(transferRow(idOf(without)).get("description")).isNull();

        HttpResponse<String> blank = transfer(staff, today, "1000", cashBox, bank, "\"   \"");
        assertThat(blank.statusCode()).as(blank.body()).isEqualTo(201);
        assertThat(transferRow(idOf(blank)).get("description")).isNull();

        HttpResponse<String> longest = transfer(staff, today, "1000", cashBox, bank, "\"" + "a".repeat(200) + "\"");
        assertThat(longest.statusCode()).as(longest.body()).isEqualTo(201);

        HttpResponse<String> tooLong = transfer(staff, today, "1000", cashBox, bank, "\"" + "a".repeat(201) + "\"");
        Errors.verify(tooLong, 400, "VALIDATION_ERROR");
        assertThat(fields(tooLong)).contains("description");
        assertThat(transferCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("Datos obligatorios: sin fecha, importe, origen o destino responde VALIDATION_ERROR en ese campo y no registra nada")
    void datosObligatorios() {
        HttpResponse<String> noDate = staff.post(URL, json(null, "1000", String.valueOf(cashBox), String.valueOf(bank), null));
        Errors.verify(noDate, 400, "VALIDATION_ERROR");
        assertThat(fields(noDate)).contains("date");

        HttpResponse<String> noAmount = staff.post(URL, json(quoted(today), null, String.valueOf(cashBox), String.valueOf(bank), null));
        Errors.verify(noAmount, 400, "VALIDATION_ERROR");
        assertThat(fields(noAmount)).contains("amount");

        HttpResponse<String> noFrom = staff.post(URL, json(quoted(today), "1000", null, String.valueOf(bank), null));
        Errors.verify(noFrom, 400, "VALIDATION_ERROR");
        assertThat(fields(noFrom)).contains("fromAccountId");

        HttpResponse<String> noTo = staff.post(URL, json(quoted(today), "1000", String.valueOf(cashBox), null, null));
        Errors.verify(noTo, 400, "VALIDATION_ERROR");
        assertThat(fields(noTo)).contains("toAccountId");

        assertThat(transferCount()).isZero();
    }

    @Test
    @DisplayName("Importe inválido: cero, negativo, con más de dos decimales o mayor al máximo responde VALIDATION_ERROR en amount")
    void importeInvalido() {
        for (String amount : List.of("0", "-500", "100.555", "10000000000")) {
            HttpResponse<String> response = transfer(staff, today, amount, cashBox, bank, null);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).as(amount).contains("amount");
        }
        assertThat(transferCount()).isZero();

        HttpResponse<String> cents = transfer(staff, today, "100.55", cashBox, bank, null);
        assertThat(cents.statusCode()).as(cents.body()).isEqualTo(201);
    }

    @Test
    @DisplayName("Después de registrar: la respuesta trae fecha, origen, destino, importe, descripción, estado y quién la registró")
    void despuesDeRegistrar() {
        HttpResponse<String> response = transfer(staff, today, "15000.50", bank, cashBox, "\"Extracción para caja chica\"");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        String body = response.body();
        assertThat((String) JsonPath.read(body, "$.date")).isEqualTo(today.toString());
        assertThat(new BigDecimal(JsonPath.read(body, "$.amount").toString())).isEqualByComparingTo("15000.50");
        assertThat(((Number) JsonPath.read(body, "$.from.id")).longValue()).isEqualTo(bank);
        assertThat((String) JsonPath.read(body, "$.from.name")).isEqualTo("Banco Nación");
        assertThat(((Number) JsonPath.read(body, "$.to.id")).longValue()).isEqualTo(cashBox);
        assertThat((String) JsonPath.read(body, "$.to.name")).isEqualTo("Caja");
        assertThat((String) JsonPath.read(body, "$.description")).isEqualTo("Extracción para caja chica");
        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("ACTIVE");
        assertThat(((Number) JsonPath.read(body, "$.createdBy.id")).longValue()).isEqualTo(staffUser);
    }

    // ------------------------------------------------------------------
    //  Fecha
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Fecha futura: con fecha de mañana responde FUTURE_TRANSACTION_DATE y no registra nada")
    void fechaFutura() {
        Errors.verify(transfer(staff, today.plusDays(1), "1000", cashBox, bank, null), 400, "FUTURE_TRANSACTION_DATE");
        assertThat(transferCount()).isZero();
    }

    @Test
    @DisplayName("Mes contable cerrado: con fecha de un mes cerrado responde ACCOUNTING_PERIOD_CLOSED con ese año y mes; en un mes abierto se registra")
    void mesContableCerrado() {
        LocalDate lastMonth = today.minusMonths(1).withDayOfMonth(15);
        jdbc.update("INSERT INTO accounting_periods (year, month, is_closed, closed_at) VALUES (?, ?, true, now())",
                lastMonth.getYear(), lastMonth.getMonthValue());

        HttpResponse<String> response = transfer(staff, lastMonth, "1000", cashBox, bank, null);

        Errors.verify(response, 409, "ACCOUNTING_PERIOD_CLOSED");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.year")).intValue()).isEqualTo(lastMonth.getYear());
        assertThat(((Number) JsonPath.read(response.body(), "$.details.month")).intValue())
                .isEqualTo(lastMonth.getMonthValue());
        assertThat(transferCount()).isZero();

        HttpResponse<String> openMonth = transfer(staff, today, "1000", cashBox, bank, null);
        assertThat(openMonth.statusCode()).as(openMonth.body()).isEqualTo(201);
    }

    // ------------------------------------------------------------------
    //  Cuentas
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Opciones de origen y destino: se puede transferir desde una cuenta a rendir y hacia una billetera virtual")
    void cuentasQueSeAceptan() {
        HttpResponse<String> settle = transfer(staff, today, "8000", toSettle, cashBox, "\"Rendición de Mario\"");
        assertThat(settle.statusCode()).as(settle.body()).isEqualTo(201);

        HttpResponse<String> wallet = transfer(staff, today, "5000", bank, virtualWallet, null);
        assertThat(wallet.statusCode()).as(wallet.body()).isEqualTo(201);

        assertThat(transferCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("Cuenta desactivada al confirmar: responde FINANCIAL_ACCOUNT_INACTIVE con el lado y el nombre de la cuenta")
    void cuentaDesactivadaAlConfirmar() {
        jdbc.update("UPDATE financial_accounts SET is_active = false WHERE id = ?", bank);

        HttpResponse<String> asTarget = transfer(staff, today, "1000", cashBox, bank, null);
        Errors.verify(asTarget, 409, "FINANCIAL_ACCOUNT_INACTIVE");
        assertThat((String) JsonPath.read(asTarget.body(), "$.details.side")).isEqualTo("TO");
        assertThat((String) JsonPath.read(asTarget.body(), "$.details.name")).isEqualTo("Banco Nación");

        HttpResponse<String> asSource = transfer(staff, today, "1000", bank, cashBox, null);
        Errors.verify(asSource, 409, "FINANCIAL_ACCOUNT_INACTIVE");
        assertThat((String) JsonPath.read(asSource.body(), "$.details.side")).isEqualTo("FROM");
        assertThat((String) JsonPath.read(asSource.body(), "$.details.name")).isEqualTo("Banco Nación");

        assertThat(transferCount()).isZero();
    }

    @Test
    @DisplayName("Cartera de cheques al confirmar: como origen o destino responde CHECKS_ACCOUNT_NOT_ALLOWED con el lado, aunque esté desactivada")
    void carteraDeChequesAlConfirmar() {
        HttpResponse<String> asSource = transfer(staff, today, "1000", checks, bank, null);
        Errors.verify(asSource, 409, "CHECKS_ACCOUNT_NOT_ALLOWED");
        assertThat((String) JsonPath.read(asSource.body(), "$.details.side")).isEqualTo("FROM");

        HttpResponse<String> asTarget = transfer(staff, today, "1000", cashBox, checks, null);
        Errors.verify(asTarget, 409, "CHECKS_ACCOUNT_NOT_ALLOWED");
        assertThat((String) JsonPath.read(asTarget.body(), "$.details.side")).isEqualTo("TO");

        jdbc.update("UPDATE financial_accounts SET is_active = false WHERE id = ?", checks);
        Errors.verify(transfer(staff, today, "1000", checks, bank, null), 409, "CHECKS_ACCOUNT_NOT_ALLOWED");

        assertThat(transferCount()).isZero();
    }

    @Test
    @DisplayName("Misma cuenta al confirmar: origen y destino iguales responde VALIDATION_ERROR en toAccountId")
    void mismaCuentaAlConfirmar() {
        HttpResponse<String> response = transfer(staff, today, "1000", cashBox, cashBox, null);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(fields(response)).contains("toAccountId");
        assertThat(transferCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("No es gasto ni ingreso: no se crea ningún gasto, ingreso vario ni cobro")
    void noEsGastoNiIngreso() {
        HttpResponse<String> response = transfer(staff, today, "20000", cashBox, bank, null);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cash_transactions", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments", Integer.class)).isZero();
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Secretaría, administrador y contador: pueden registrar; portero, profesor, socio y cobrador reciben FORBIDDEN")
    void permisos() {
        for (String role : List.of("ADMIN", "ACCOUNTANT")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            HttpResponse<String> response = transfer(loggedIn(email), today, "1000", cashBox, bank, null);
            assertThat(response.statusCode()).as(role + " " + response.body()).isEqualTo(201);
        }
        for (String role : List.of("GATEKEEPER", "TEACHER", "MEMBER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Errors.verify(transfer(loggedIn(email), today, "1000", cashBox, bank, null), 403, "FORBIDDEN");
        }
        assertThat(transferCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("Cuenta inexistente: un origen o destino que no existe responde VALIDATION_ERROR en ese campo")
    void cuentaInexistente() {
        HttpResponse<String> source = transfer(staff, today, "1000", 99999, bank, null);
        Errors.verify(source, 400, "VALIDATION_ERROR");
        assertThat(fields(source)).contains("fromAccountId");

        HttpResponse<String> target = transfer(staff, today, "1000", cashBox, 99999, null);
        Errors.verify(target, 400, "VALIDATION_ERROR");
        assertThat(fields(target)).contains("toAccountId");

        assertThat(transferCount()).isZero();
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no registra nada")
    void sinSesion() {
        Errors.verify(transfer(new Client(port), today, "1000", cashBox, bank, null), 401, "UNAUTHENTICATED");
        assertThat(transferCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    /** Pide la transferencia; {@code description} va ya escrita como JSON (entre comillas) o null. */
    private static HttpResponse<String> transfer(Client client, LocalDate date, String amount, long from, long to,
                                                 String description) {
        return client.post(URL, json(quoted(date), amount, String.valueOf(from), String.valueOf(to), description));
    }

    /** Arma el cuerpo con los valores ya escritos como JSON; un null deja el campo afuera. */
    private static String json(String date, String amount, String from, String to, String description) {
        StringBuilder body = new StringBuilder("{");
        append(body, "date", date);
        append(body, "amount", amount);
        append(body, "fromAccountId", from);
        append(body, "toAccountId", to);
        append(body, "description", description);
        return body.append('}').toString();
    }

    private static void append(StringBuilder body, String name, String value) {
        if (value == null) {
            return;
        }
        if (body.length() > 1) {
            body.append(", ");
        }
        body.append('"').append(name).append("\": ").append(value);
    }

    private static String quoted(LocalDate date) {
        return "\"" + date + "\"";
    }

    private static long idOf(HttpResponse<String> response) {
        return ((Number) JsonPath.read(response.body(), "$.id")).longValue();
    }

    private static List<String> fields(HttpResponse<String> response) {
        return JsonPath.read(response.body(), "$.details.fields");
    }

    private long userId(String email) {
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private long financialAccount(String code, String name, String type, String numberCode) {
        long account = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, 'ASSET', true, true) RETURNING id", Long.class, numberCode, name);
        return jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id, is_active) "
                + "VALUES (?, ?, ?::financial_account_type, ?, true) RETURNING id", Long.class, code, name, type, account);
    }

    private Map<String, Object> transferRow(long id) {
        return jdbc.queryForMap("SELECT * FROM account_transfers WHERE id = ?", id);
    }

    private int transferCount() {
        return jdbc.queryForObject("SELECT count(*) FROM account_transfers", Integer.class);
    }
}
