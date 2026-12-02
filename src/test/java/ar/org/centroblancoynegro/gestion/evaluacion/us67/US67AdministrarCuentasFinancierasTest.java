package ar.org.centroblancoynegro.gestion.evaluacion.us67;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-67 · Administrar cuentas financieras.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Acciones disponibles" y "Opciones del
 * desplegable" son de la pantalla y van en la lista de verificación del frontend.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-67 · Administrar cuentas financieras")
class US67AdministrarCuentasFinancierasTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión del contador ya iniciada. */
    Client accountant;

    /** Cuenta del plan de activo, imputable y activa, para colgar las cuentas financieras. */
    long cashPlanAccount;

    /** Cuenta del plan de resultado, para imputar gastos e ingresos varios. */
    long resultPlanAccount;

    /** Medio de pago para los movimientos de prueba. */
    long paymentMethod;

    /** Para que cada pago de prueba tenga su propio número de recibo. */
    int nextReceipt;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (cuentas financieras, medios de pago, pagos, movimientos, cobradores, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, billing_periods "
                + "RESTART IDENTITY CASCADE");
        data = new TestData(jdbc);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        accountant = loggedIn("contador@gmail.com");

        cashPlanAccount = createPlanAccount("1.1.1.01.001", "Caja", "ASSET", true, true);
        resultPlanAccount = createPlanAccount("5.1.1.01.003", "Gastos varios", "EXPENSE", true, true);
        paymentMethod = jdbc.queryForObject(
                "INSERT INTO payment_methods (name) VALUES ('Efectivo') RETURNING id", Long.class);
        nextReceipt = 1;
    }

    // ------------------------------------------------------------------
    //  Ver
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado: trae activas e inactivas con todos sus datos")
    void listado() {
        long active = createFinancialAccount("Caja central", "CAJA-01", "CASH", cashPlanAccount, true);
        long inactive = createFinancialAccount("Cheques de terceros", null, "CHECKS", cashPlanAccount, false);

        HttpResponse<String> response = accountant.get("/api/financial-accounts");

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> a = findInList(response.body(), active);
        assertThat(a.get("name")).isEqualTo("Caja central");
        assertThat(a.get("code")).isEqualTo("CAJA-01");
        assertThat(a.get("accountType")).isEqualTo("CASH");
        assertThat(a.get("isActive")).isEqualTo(true);
        assertThat(a.get("hasMovements")).isEqualTo(false);
        assertThat(a.get("activeCollector")).isNull();
        assertThat(decimal(a.get("balance"))).isEqualByComparingTo("0");
        Map<String, Object> planAccount = (Map<String, Object>) a.get("account");
        assertThat(((Number) planAccount.get("id")).longValue()).isEqualTo(cashPlanAccount);
        assertThat(planAccount.get("numberCode")).isEqualTo("1.1.1.01.001");
        assertThat(planAccount.get("name")).isEqualTo("Caja");

        Map<String, Object> i = findInList(response.body(), inactive);
        assertThat(i.get("code")).isNull();
        assertThat(i.get("accountType")).isEqualTo("CHECKS");
        assertThat(i.get("isActive")).isEqualTo(false);
    }

    @Test
    @DisplayName("Saldo: lo que entró menos lo que salió, sin contar los movimientos anulados")
    void saldo() {
        long account = createFinancialAccount("Caja central", "CAJA-01", "CASH", cashPlanAccount, true);
        long other = createFinancialAccount("Banco Nación", "BCO-01", "BANK", cashPlanAccount, true);

        createPayment(account, "10000.00", false);         // entra
        createCashTransaction("INCOME", account, "3000.00", false);  // entra
        createTransfer(other, account, "2000.00", false);  // entra
        createCashTransaction("EXPENSE", account, "1500.50", false); // sale
        createTransfer(account, other, "4000.00", false);  // sale
        createPayment(account, "7000.00", true);           // anulado: no cuenta
        createCashTransaction("EXPENSE", account, "800.00", true);   // anulado: no cuenta
        createTransfer(other, account, "600.00", true);    // anulado: no cuenta

        HttpResponse<String> response = accountant.get("/api/financial-accounts");

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> a = findInList(response.body(), account);
        // 10000 + 3000 + 2000 - 1500,50 - 4000
        assertThat(decimal(a.get("balance"))).isEqualByComparingTo("9499.50");
        assertThat(a.get("hasMovements")).isEqualTo(true);
    }

    // ------------------------------------------------------------------
    //  Alta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Alta válida: queda creada, activa y con saldo cero")
    void altaValida() {
        HttpResponse<String> response = accountant.post("/api/financial-accounts", """
                { "name": "Banco Nación cta. cte.", "code": "BCO-01",
                  "accountType": "BANK", "accountId": %d }
                """.formatted(cashPlanAccount));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith("/api/financial-accounts/" + id));
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Banco Nación cta. cte.");
        assertThat((String) JsonPath.read(response.body(), "$.code")).isEqualTo("BCO-01");
        assertThat((String) JsonPath.read(response.body(), "$.accountType")).isEqualTo("BANK");
        assertThat(((Number) JsonPath.read(response.body(), "$.account.id")).longValue()).isEqualTo(cashPlanAccount);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();
        assertThat(decimal(JsonPath.read(response.body(), "$.balance"))).isEqualByComparingTo("0");

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM financial_accounts WHERE id = ?", id);
        assertThat(row.get("name")).isEqualTo("Banco Nación cta. cte.");
        assertThat(row.get("code")).isEqualTo("BCO-01");
        assertThat(((Number) row.get("account_id")).longValue()).isEqualTo(cashPlanAccount);
        assertThat(row.get("is_active")).isEqualTo(true);
        assertThat(typeInDatabase(id)).isEqualTo("BANK");
    }

    @Test
    @DisplayName("Datos obligatorios: sin nombre, tipo ni cuenta del plan se rechaza y se señalan los tres")
    void datosObligatorios() {
        HttpResponse<String> response = accountant.post("/api/financial-accounts", """
                { "name": "   ", "code": null, "accountType": null, "accountId": null }
                """);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).containsExactlyInAnyOrder("name", "accountType", "accountId");
        assertThat(financialAccountCount()).isZero();
    }

    @Test
    @DisplayName("Código repetido al crear: se rechaza aunque lo tenga una cuenta inactiva, y se informa cuál")
    void codigoRepetidoAlCrear() {
        long existing = createFinancialAccount("Banco viejo", "BCO-01", "BANK", cashPlanAccount, false);

        HttpResponse<String> response = accountant.post("/api/financial-accounts", """
                { "name": "Banco Nación", "code": "BCO-01", "accountType": "BANK", "accountId": %d }
                """.formatted(cashPlanAccount));

        Errors.verify(response, 409, "DUPLICATE_CODE");
        verifyReportedFinancialAccount(response.body(), existing, "BCO-01", "Banco viejo");
        assertThat(financialAccountCount()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    //  Cuenta del plan
    // ------------------------------------------------------------------

    @ParameterizedTest(name = "Cuenta del plan inválida al crear: {0}")
    @ValueSource(strings = {"INACTIVE", "NOT_POSTABLE", "NOT_ASSET"})
    void cuentaDelPlanInvalidaAlCrear(String reason) {
        long planAccount = switch (reason) {
            case "INACTIVE" -> createPlanAccount("1.1.1.01.009", "Caja vieja", "ASSET", true, false);
            case "NOT_POSTABLE" -> createPlanAccount("1.1.1.00.000", "Caja y bancos", "ASSET", false, true);
            default -> createPlanAccount("4.1.1.01.001", "Cuotas sociales", "INCOME", true, true);
        };

        HttpResponse<String> response = accountant.post("/api/financial-accounts", """
                { "name": "Caja nueva", "code": null, "accountType": "CASH", "accountId": %d }
                """.formatted(planAccount));

        Errors.verify(response, 409, "INVALID_ACCOUNT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo(reason);
        assertThat(financialAccountCount()).isZero();
    }

    @Test
    @DisplayName("Cuenta del plan inválida al editar: se rechaza y la cuenta financiera no cambia")
    void cuentaDelPlanInvalidaAlEditar() {
        long id = createFinancialAccount("Caja central", "CAJA-01", "CASH", cashPlanAccount, true);
        long inactivePlan = createPlanAccount("1.1.1.01.009", "Caja vieja", "ASSET", true, false);

        HttpResponse<String> response = accountant.put("/api/financial-accounts/" + id, """
                { "name": "Caja central", "code": "CAJA-01", "accountType": "CASH", "accountId": %d }
                """.formatted(inactivePlan));

        Errors.verify(response, 409, "INVALID_ACCOUNT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("INACTIVE");
        assertThat(jdbc.queryForObject("SELECT account_id FROM financial_accounts WHERE id = ?",
                Long.class, id)).isEqualTo(cashPlanAccount);
    }

    // ------------------------------------------------------------------
    //  Editar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Editar datos: queda con el nombre, el código y la cuenta del plan nuevos")
    void editarDatos() {
        long id = createFinancialAccount("Caja", "CAJA-01", "CASH", cashPlanAccount, true);
        long otherPlan = createPlanAccount("1.1.1.01.002", "Caja chica", "ASSET", true, true);

        HttpResponse<String> response = accountant.put("/api/financial-accounts/" + id, """
                { "name": "Caja chica sede", "code": "CCH-01", "accountType": "CASH", "accountId": %d }
                """.formatted(otherPlan));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Caja chica sede");
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM financial_accounts WHERE id = ?", id);
        assertThat(row.get("name")).isEqualTo("Caja chica sede");
        assertThat(row.get("code")).isEqualTo("CCH-01");
        assertThat(((Number) row.get("account_id")).longValue()).isEqualTo(otherPlan);
    }

    @Test
    @DisplayName("Código repetido al editar: se rechaza aunque lo tenga una cuenta inactiva, y se informa cuál")
    void codigoRepetidoAlEditar() {
        long existing = createFinancialAccount("Banco viejo", "BCO-01", "BANK", cashPlanAccount, false);
        long id = createFinancialAccount("Banco Nación", "BCO-02", "BANK", cashPlanAccount, true);

        HttpResponse<String> response = accountant.put("/api/financial-accounts/" + id, """
                { "name": "Banco Nación", "code": "BCO-01", "accountType": "BANK", "accountId": %d }
                """.formatted(cashPlanAccount));

        Errors.verify(response, 409, "DUPLICATE_CODE");
        verifyReportedFinancialAccount(response.body(), existing, "BCO-01", "Banco viejo");
        assertThat(jdbc.queryForObject("SELECT code FROM financial_accounts WHERE id = ?",
                String.class, id)).isEqualTo("BCO-02");
    }

    @Test
    @DisplayName("Cambiar el tipo sin movimientos: queda con el tipo nuevo")
    void cambiarElTipoSinMovimientos() {
        long id = createFinancialAccount("Mercado Pago", null, "BANK", cashPlanAccount, true);

        HttpResponse<String> response = accountant.put("/api/financial-accounts/" + id, """
                { "name": "Mercado Pago", "code": null, "accountType": "WALLET", "accountId": %d }
                """.formatted(cashPlanAccount));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.accountType")).isEqualTo("WALLET");
        assertThat(typeInDatabase(id)).isEqualTo("WALLET");
    }

    @Test
    @DisplayName("Cambiar el tipo con movimientos: se rechaza y el tipo no cambia")
    void cambiarElTipoConMovimientos() {
        long id = createFinancialAccount("Banco Nación", "BCO-01", "BANK", cashPlanAccount, true);
        createPayment(id, "5000.00", false);

        HttpResponse<String> response = accountant.put("/api/financial-accounts/" + id, """
                { "name": "Banco Nación", "code": "BCO-01", "accountType": "CASH", "accountId": %d }
                """.formatted(cashPlanAccount));

        Errors.verify(response, 409, "TYPE_CHANGE_NOT_ALLOWED");
        assertThat(typeInDatabase(id)).isEqualTo("BANK");
    }

    @Test
    @DisplayName("Cambiar el tipo con movimientos: también se rechaza si el único movimiento está anulado")
    void cambiarElTipoConMovimientoAnulado() {
        long id = createFinancialAccount("Banco Nación", "BCO-01", "BANK", cashPlanAccount, true);
        createCashTransaction("EXPENSE", id, "900.00", true);

        HttpResponse<String> response = accountant.put("/api/financial-accounts/" + id, """
                { "name": "Banco Nación", "code": "BCO-01", "accountType": "CASH", "accountId": %d }
                """.formatted(cashPlanAccount));

        Errors.verify(response, 409, "TYPE_CHANGE_NOT_ALLOWED");
        assertThat(typeInDatabase(id)).isEqualTo("BANK");
    }

    // ------------------------------------------------------------------
    //  Desactivar y reactivar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Desactivar: con saldo cero queda inactiva")
    void desactivar() {
        long id = createFinancialAccount("Caja vieja", null, "CASH", cashPlanAccount, true);

        HttpResponse<String> response = accountant.post("/api/financial-accounts/" + id + "/deactivate");

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(isActive(id)).isFalse();
    }

    @Test
    @DisplayName("Saldo distinto de cero: no se desactiva y se informa el saldo")
    void saldoDistintoDeCero() {
        long id = createFinancialAccount("Mercado Pago", null, "WALLET", cashPlanAccount, true);
        createPayment(id, "124500.00", false);

        HttpResponse<String> response = accountant.post("/api/financial-accounts/" + id + "/deactivate");

        Errors.verify(response, 409, "NONZERO_BALANCE");
        assertThat(decimal(JsonPath.read(response.body(), "$.details.balance"))).isEqualByComparingTo("124500");
        assertThat(isActive(id)).isTrue();
    }

    @Test
    @DisplayName("Cuenta de un cobrador activo: no se desactiva y se informa de qué cobrador es")
    void cuentaDeUnCobradorActivo() {
        long id = createFinancialAccount("A rendir — Carlos Ibáñez", "REN-02", "TO_SETTLE", cashPlanAccount, true);
        long collector = createCollector("Carlos", "Ibáñez", id);

        HttpResponse<String> response = accountant.post("/api/financial-accounts/" + id + "/deactivate");

        Errors.verify(response, 409, "ACTIVE_COLLECTOR_ACCOUNT");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.collector.id")).longValue()).isEqualTo(collector);
        assertThat((String) JsonPath.read(response.body(), "$.details.collector.firstName")).isEqualTo("Carlos");
        assertThat((String) JsonPath.read(response.body(), "$.details.collector.lastName")).isEqualTo("Ibáñez");
        assertThat(isActive(id)).isTrue();
    }

    @Test
    @DisplayName("Reactivar: vuelve a quedar activa")
    void reactivar() {
        long id = createFinancialAccount("Cheques de terceros", null, "CHECKS", cashPlanAccount, false);

        HttpResponse<String> response = accountant.post("/api/financial-accounts/" + id + "/reactivate");

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(isActive(id)).isTrue();
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo administrador o contador: la secretaría no puede crear, editar, desactivar ni reactivar")
    void soloAdministradorOContador() {
        long active = createFinancialAccount("Caja central", "CAJA-01", "CASH", cashPlanAccount, true);
        long inactive = createFinancialAccount("Caja vieja", null, "CASH", cashPlanAccount, false);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        Client staff = loggedIn("secretaria@gmail.com");

        Errors.verify(staff.post("/api/financial-accounts", """
                { "name": "Caja nueva", "code": null, "accountType": "CASH", "accountId": %d }
                """.formatted(cashPlanAccount)), 403, "FORBIDDEN");
        Errors.verify(staff.put("/api/financial-accounts/" + active, """
                { "name": "Otro nombre", "code": "CAJA-01", "accountType": "CASH", "accountId": %d }
                """.formatted(cashPlanAccount)), 403, "FORBIDDEN");
        Errors.verify(staff.post("/api/financial-accounts/" + active + "/deactivate"), 403, "FORBIDDEN");
        Errors.verify(staff.post("/api/financial-accounts/" + inactive + "/reactivate"), 403, "FORBIDDEN");

        assertThat(financialAccountCount()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT name FROM financial_accounts WHERE id = ?",
                String.class, active)).isEqualTo("Caja central");
        assertThat(isActive(active)).isTrue();
        assertThat(isActive(inactive)).isFalse();
    }

    @Test
    @DisplayName("Solo administrador o contador: el administrador también puede crear")
    void administradorPuedeCrear() {
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client admin = loggedIn("admin@gmail.com");

        HttpResponse<String> response = admin.post("/api/financial-accounts", """
                { "name": "Caja central", "code": null, "accountType": "CASH", "accountId": %d }
                """.formatted(cashPlanAccount));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(financialAccountCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Secretario puede visualizar: la secretaría ve el listado")
    void secretarioPuedeVisualizar() {
        long id = createFinancialAccount("Caja central", "CAJA-01", "CASH", cashPlanAccount, true);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        Client staff = loggedIn("secretaria@gmail.com");

        HttpResponse<String> response = staff.get("/api/financial-accounts");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(findInList(response.body(), id).get("name")).isEqualTo("Caja central");
    }

    // ------------------------------------------------------------------
    //  Lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Los movimientos no cambian: editar una cuenta con movimientos los deja asociados")
    void editarNoCambiaLosMovimientos() {
        long id = createFinancialAccount("Banco Nación", "BCO-01", "BANK", cashPlanAccount, true);
        long payment = createPayment(id, "5000.00", false);

        HttpResponse<String> response = accountant.put("/api/financial-accounts/" + id, """
                { "name": "Banco Nación cta. cte.", "code": "BCO-01", "accountType": "BANK", "accountId": %d }
                """.formatted(cashPlanAccount));

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT financial_account_id, status::text AS status FROM payments WHERE id = ?", payment);
        assertThat(((Number) row.get("financial_account_id")).longValue()).isEqualTo(id);
        assertThat(row.get("status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("Los movimientos no cambian: desactivar una cuenta con movimientos los deja asociados")
    void desactivarNoCambiaLosMovimientos() {
        long id = createFinancialAccount("Caja vieja", null, "CASH", cashPlanAccount, true);
        long payment = createPayment(id, "1000.00", false);
        long expense = createCashTransaction("EXPENSE", id, "1000.00", false); // saldo cero

        HttpResponse<String> response = accountant.post("/api/financial-accounts/" + id + "/deactivate");

        assertThat(response.statusCode()).isEqualTo(204);
        Map<String, Object> p = jdbc.queryForMap(
                "SELECT financial_account_id, status::text AS status FROM payments WHERE id = ?", payment);
        assertThat(((Number) p.get("financial_account_id")).longValue()).isEqualTo(id);
        assertThat(p.get("status")).isEqualTo("ACTIVE");
        Map<String, Object> e = jdbc.queryForMap(
                "SELECT financial_account_id, status::text AS status FROM cash_transactions WHERE id = ?", expense);
        assertThat(((Number) e.get("financial_account_id")).longValue()).isEqualTo(id);
        assertThat(e.get("status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("Sin borrado: un DELETE no borra la cuenta")
    void sinBorrado() {
        long id = createFinancialAccount("Caja central", "CAJA-01", "CASH", cashPlanAccount, true);

        HttpResponse<String> response = accountant.delete("/api/financial-accounts/" + id);

        assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
        assertThat(financialAccountCount()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sin sesión: el listado responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Client anonymous = new Client(port);

        HttpResponse<String> response = anonymous.get("/api/financial-accounts");

        Errors.verify(response, 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private long createPlanAccount(String numberCode, String name, String type, boolean postable, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                        + "VALUES (?, ?, CAST(? AS account_type), ?, ?) RETURNING id",
                Long.class, numberCode, name, type, postable, active);
    }

    private long createFinancialAccount(String name, String code, String type, long planAccountId, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO financial_accounts (name, code, account_type, account_id, is_active) "
                        + "VALUES (?, ?, CAST(? AS financial_account_type), ?, ?) RETURNING id",
                Long.class, name, code, type, planAccountId, active);
    }

    /** Un cobro a socios que entra en la cuenta. cancelled = anulado. */
    private long createPayment(long financialAccountId, String amount, boolean cancelled) {
        String receipt = "S-%05d".formatted(nextReceipt++);
        return jdbc.queryForObject(
                "INSERT INTO payments (receipt_number, payment_method_id, financial_account_id, paid_on, "
                        + "total_amount, status, cancelled_on) "
                        + "VALUES (?, ?, ?, DATE '2026-03-05', CAST(? AS numeric), "
                        + "CAST(? AS record_status), ?) RETURNING id",
                Long.class, receipt, paymentMethod, financialAccountId, amount,
                cancelled ? "CANCELLED" : "ACTIVE",
                cancelled ? java.sql.Date.valueOf("2026-03-06") : null);
    }

    /** Un gasto (EXPENSE) o ingreso vario (INCOME) en la cuenta. cancelled = anulado. */
    private long createCashTransaction(String direction, long financialAccountId, String amount, boolean cancelled) {
        return jdbc.queryForObject(
                "INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                        + "payment_method_id, transaction_date, description, total_amount, status, cancelled_on) "
                        + "VALUES (CAST(? AS transaction_direction), ?, ?, ?, DATE '2026-03-05', "
                        + "'Movimiento de prueba', CAST(? AS numeric), CAST(? AS record_status), ?) RETURNING id",
                Long.class, direction, resultPlanAccount, financialAccountId, paymentMethod, amount,
                cancelled ? "CANCELLED" : "ACTIVE",
                cancelled ? java.sql.Date.valueOf("2026-03-06") : null);
    }

    /** Una transferencia entre cuentas propias. cancelled = anulada. */
    private long createTransfer(long fromId, long toId, String amount, boolean cancelled) {
        return jdbc.queryForObject(
                "INSERT INTO account_transfers (from_financial_account_id, to_financial_account_id, "
                        + "transfer_date, amount, status, cancelled_on) "
                        + "VALUES (?, ?, DATE '2026-03-05', CAST(? AS numeric), CAST(? AS record_status), ?) "
                        + "RETURNING id",
                Long.class, fromId, toId, amount,
                cancelled ? "CANCELLED" : "ACTIVE",
                cancelled ? java.sql.Date.valueOf("2026-03-06") : null);
    }

    /** Un cobrador activo con esa cuenta a rendir. Devuelve el id del cobrador. */
    private long createCollector(String firstName, String lastName, long financialAccountId) {
        Long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name) VALUES (?, ?) RETURNING id",
                Long.class, firstName, lastName);
        return jdbc.queryForObject(
                "INSERT INTO collectors (person_id, financial_account_id) VALUES (?, ?) RETURNING id",
                Long.class, person, financialAccountId);
    }

    /** Busca una cuenta financiera por id en la respuesta del listado. */
    private Map<String, Object> findInList(String body, long id) {
        List<Map<String, Object>> found = JsonPath.read(body, "$[?(@.id == " + id + ")]");
        assertThat(found).as("la cuenta financiera %d en el listado", id).hasSize(1);
        return found.get(0);
    }

    private void verifyReportedFinancialAccount(String body, long id, String code, String name) {
        assertThat(((Number) JsonPath.read(body, "$.details.financialAccount.id")).longValue()).isEqualTo(id);
        assertThat((String) JsonPath.read(body, "$.details.financialAccount.code")).isEqualTo(code);
        assertThat((String) JsonPath.read(body, "$.details.financialAccount.name")).isEqualTo(name);
    }

    /** Convierte un número del JSON (entero, decimal o texto) a BigDecimal para comparar importes. */
    private BigDecimal decimal(Object value) {
        assertThat(value).as("importe en la respuesta").isNotNull();
        return new BigDecimal(value.toString());
    }

    private int financialAccountCount() {
        return jdbc.queryForObject("SELECT count(*) FROM financial_accounts", Integer.class);
    }

    private boolean isActive(long id) {
        return jdbc.queryForObject("SELECT is_active FROM financial_accounts WHERE id = ?", Boolean.class, id);
    }

    private String typeInDatabase(long id) {
        return jdbc.queryForObject("SELECT account_type::text FROM financial_accounts WHERE id = ?",
                String.class, id);
    }
}
