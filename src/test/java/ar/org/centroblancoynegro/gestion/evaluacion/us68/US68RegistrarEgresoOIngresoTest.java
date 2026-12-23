package ar.org.centroblancoynegro.gestion.evaluacion.us68;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.LinkedHashMap;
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
 * Tests ocultos de la US-68 · Registrar un gasto o ingreso vario.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador. Después de cada
 * registro miran la base para confirmar qué quedó guardado.
 *
 * Datos base: cuentas del plan «Mantenimiento» (gasto) y «Donaciones»
 * (ingreso), la caja y el banco, la cartera de cheques, y los medios
 * Efectivo (caja), Transferencia (banco), Cheque (cartera) y Mercado Pago
 * (sin tipo de cuenta). El tercero «Ferretería Ríos SRL» está activo.
 *
 * El mensaje y el formulario limpio después de registrar, la fecha propuesta,
 * el tercero que viene en la ruta y que elegir un tercero borre el nombre
 * ocasional son de la pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-68 · Registrar un gasto o ingreso vario")
class US68RegistrarEgresoOIngresoTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/cash-transactions";

    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long maintenance;

    long donations;

    long cashBox;

    long bank;

    long checkWallet;

    long cashMethod;

    long transferMethod;

    long checkMethod;

    long walletMethod;

    long hardware;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (movimientos, cargos, pagos, cheques, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billing_periods, billable_concepts, "
                + "payment_methods, financial_accounts, accounting_periods, third_parties RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = userId("secretaria@gmail.com");
        staff = loggedIn("secretaria@gmail.com");

        maintenance = createAccount("5.2.1.01.001", "Mantenimiento y reparaciones", "EXPENSE");
        donations = createAccount("4.3.1.01.001", "Donaciones y aportes varios", "INCOME");
        cashBox = financialAccount("CAJA", "Caja sede", "CASH", createAccount("1.1.1.01.001", "Caja", "ASSET"), true);
        bank = financialAccount("BNA", "Banco Nación cta. cte.", "BANK",
                createAccount("1.1.1.02.001", "Banco Nación", "ASSET"), true);
        checkWallet = financialAccount("CARTERA", "Cartera de cheques", "CHECKS",
                createAccount("1.1.1.03.001", "Valores a depositar", "ASSET"), true);
        cashMethod = paymentMethod("CASH", "Efectivo", "CASH", true);
        transferMethod = paymentMethod("TRANSFER", "Transferencia", "BANK", true);
        checkMethod = paymentMethod("CHECK", "Cheque", "CHECKS", true);
        walletMethod = paymentMethod("MP", "Mercado Pago", null, true);
        hardware = thirdParty("Ferretería Ríos SRL", "30-71234567-8", true);
    }

    // ------------------------------------------------------------------
    //  Registro válido
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Gasto válido: queda registrado vigente, con todos sus datos y con quién lo registró")
    void gastoValido() {
        Map<String, Object> body = expense("Arreglo de la bomba de agua", "48500.50", maintenance, bank, transferMethod);
        body.put("thirdPartyId", hardware);
        body.put("document", document("FACTURA_B", "0003-00012873", today));

        HttpResponse<String> response = staff.post(URL, json(body));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        String json = response.body();
        long id = ((Number) JsonPath.read(json, "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith(URL + "/" + id));
        assertThat((String) JsonPath.read(json, "$.direction")).isEqualTo("EXPENSE");
        assertThat((String) JsonPath.read(json, "$.status")).isEqualTo("ACTIVE");
        assertThat((String) JsonPath.read(json, "$.date")).isEqualTo(today.toString());
        assertThat((String) JsonPath.read(json, "$.description")).isEqualTo("Arreglo de la bomba de agua");
        assertThat(amount(json, "$.amount")).isEqualByComparingTo("48500.50");
        assertThat(((Number) JsonPath.read(json, "$.resultAccount.id")).longValue()).isEqualTo(maintenance);
        assertThat((String) JsonPath.read(json, "$.resultAccount.numberCode")).isEqualTo("5.2.1.01.001");
        assertThat(((Number) JsonPath.read(json, "$.financialAccount.id")).longValue()).isEqualTo(bank);
        assertThat(((Number) JsonPath.read(json, "$.paymentMethod.id")).longValue()).isEqualTo(transferMethod);
        assertThat(((Number) JsonPath.read(json, "$.thirdParty.id")).longValue()).isEqualTo(hardware);
        assertThat(((Number) JsonPath.read(json, "$.createdBy.id")).longValue()).isEqualTo(staffUser);

        Map<String, Object> row = row(id);
        assertThat(row.get("direction")).isEqualTo("EXPENSE");
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(row.get("transaction_date").toString()).isEqualTo(today.toString());
        assertThat(row.get("description")).isEqualTo("Arreglo de la bomba de agua");
        assertThat(new BigDecimal(row.get("total_amount").toString())).isEqualByComparingTo("48500.50");
        assertThat(((Number) row.get("result_account_id")).longValue()).isEqualTo(maintenance);
        assertThat(((Number) row.get("financial_account_id")).longValue()).isEqualTo(bank);
        assertThat(((Number) row.get("payment_method_id")).longValue()).isEqualTo(transferMethod);
        assertThat(((Number) row.get("created_by_user_id")).longValue()).isEqualTo(staffUser);
        assertThat(row.get("cancelled_on")).isNull();
    }

    @Test
    @DisplayName("Ingreso vario válido: queda registrado vigente, como ingreso y con quién lo registró")
    void ingresoVarioValido() {
        HttpResponse<String> response = staff.post(URL,
                json(income("Donación para la pileta", "120000", donations, cashBox, cashMethod)));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat((String) JsonPath.read(response.body(), "$.direction")).isEqualTo("INCOME");
        Map<String, Object> row = row(id);
        assertThat(row.get("direction")).isEqualTo("INCOME");
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(new BigDecimal(row.get("total_amount").toString())).isEqualByComparingTo("120000");
        assertThat(((Number) row.get("result_account_id")).longValue()).isEqualTo(donations);
        assertThat(((Number) row.get("financial_account_id")).longValue()).isEqualTo(cashBox);
        assertThat(((Number) row.get("created_by_user_id")).longValue()).isEqualTo(staffUser);
    }

    @Test
    @DisplayName("Datos obligatorios: sin dirección, fecha, descripción, importe, cuenta del plan, cuenta financiera o medio responde VALIDATION_ERROR con esos campos")
    void datosObligatorios() {
        HttpResponse<String> empty = staff.post(URL, "{}");
        Map<String, Object> blank = expense("   ", "100", maintenance, cashBox, cashMethod);
        Map<String, Object> ghosts = expense("Arreglo", "100", 99999, 99998, 99997);
        Map<String, Object> tooLong = expense("x".repeat(201), "100", maintenance, cashBox, cashMethod);

        Errors.verify(empty, 400, "VALIDATION_ERROR");
        assertThat(fields(empty)).contains("direction", "date", "description", "amount", "resultAccountId",
                "financialAccountId", "paymentMethodId");
        HttpResponse<String> blankResponse = staff.post(URL, json(blank));
        Errors.verify(blankResponse, 400, "VALIDATION_ERROR");
        assertThat(fields(blankResponse)).contains("description");
        HttpResponse<String> ghostResponse = staff.post(URL, json(ghosts));
        Errors.verify(ghostResponse, 400, "VALIDATION_ERROR");
        assertThat(fields(ghostResponse)).contains("resultAccountId", "financialAccountId", "paymentMethodId");
        HttpResponse<String> longResponse = staff.post(URL, json(tooLong));
        Errors.verify(longResponse, 400, "VALIDATION_ERROR");
        assertThat(fields(longResponse)).contains("description");
        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("Importe no positivo: cero o negativo responde VALIDATION_ERROR en amount")
    void importeNoPositivo() {
        for (String value : List.of("0", "-1500")) {
            HttpResponse<String> response = staff.post(URL,
                    json(expense("Arreglo", value, maintenance, cashBox, cashMethod)));
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).as(value).contains("amount");
        }
        assertThat(count()).isZero();
    }

    // ------------------------------------------------------------------
    //  Fecha
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Fecha futura: con fecha de mañana responde FUTURE_TRANSACTION_DATE; con la de hoy se registra")
    void fechaFutura() {
        Map<String, Object> tomorrow = expense("Arreglo", "100", maintenance, cashBox, cashMethod);
        tomorrow.put("date", today.plusDays(1).toString());

        Errors.verify(staff.post(URL, json(tomorrow)), 400, "FUTURE_TRANSACTION_DATE");
        assertThat(count()).isZero();
        assertThat(staff.post(URL, json(expense("Arreglo", "100", maintenance, cashBox, cashMethod))).statusCode())
                .isEqualTo(201);
    }

    @Test
    @DisplayName("Mes contable cerrado: una fecha de un mes cerrado responde ACCOUNTING_PERIOD_CLOSED con el año y el mes")
    void mesContableCerrado() {
        LocalDate closed = today.minusMonths(1).withDayOfMonth(20);
        jdbc.update("INSERT INTO accounting_periods (year, month, is_closed, closed_at) VALUES (?, ?, true, now())",
                closed.getYear(), closed.getMonthValue());
        Map<String, Object> body = income("Donación", "5000", donations, cashBox, cashMethod);
        body.put("date", closed.toString());

        HttpResponse<String> response = staff.post(URL, json(body));

        Errors.verify(response, 409, "ACCOUNTING_PERIOD_CLOSED");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.year")).intValue()).isEqualTo(closed.getYear());
        assertThat(((Number) JsonPath.read(response.body(), "$.details.month")).intValue())
                .isEqualTo(closed.getMonthValue());
        assertThat(count()).isZero();
    }

    // ------------------------------------------------------------------
    //  Cuenta del plan
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Opciones según la dirección: las cuentas del plan traen su tipo, si son imputables y si están activas")
    void opcionesSegunLaDireccion() {
        long inactive = account("5.2.1.01.002", "Pintura", "EXPENSE", true, false);
        long title = account("5.2.1.01", "Mantenimiento", "EXPENSE", false, true);

        List<Map<String, Object>> accounts = JsonPath.read(staff.get("/api/accounts").body(), "$");

        assertThat(byId(accounts, maintenance)).containsEntry("accountType", "EXPENSE")
                .containsEntry("isPostable", true).containsEntry("isActive", true);
        assertThat(byId(accounts, donations)).containsEntry("accountType", "INCOME");
        assertThat(byId(accounts, inactive)).containsEntry("isActive", false);
        assertThat(byId(accounts, title)).containsEntry("isPostable", false);
    }

    @Test
    @DisplayName("Cuenta del plan inválida al confirmar: desactivada, no imputable o del tipo contrario responde INVALID_ACCOUNT con el motivo")
    void cuentaDelPlanInvalidaAlConfirmar() {
        long inactive = account("5.2.1.01.002", "Pintura", "EXPENSE", true, false);
        long title = account("5.2.1.01", "Mantenimiento", "EXPENSE", false, true);

        assertInvalidAccount(expense("Arreglo", "100", inactive, cashBox, cashMethod), "INACTIVE");
        assertInvalidAccount(expense("Arreglo", "100", title, cashBox, cashMethod), "NOT_POSTABLE");
        assertInvalidAccount(expense("Arreglo", "100", donations, cashBox, cashMethod), "NOT_EXPENSE");
        assertInvalidAccount(income("Donación", "100", maintenance, cashBox, cashMethod), "NOT_INCOME");
        assertThat(count()).isZero();
    }

    // ------------------------------------------------------------------
    //  Cuenta financiera y medio
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Opciones de cuenta y medio: los medios traen el tipo de cuenta que admiten y las cuentas su tipo, y los dos si están activos")
    void opcionesDeCuentaYMedio() {
        long oldMethod = paymentMethod("OLD", "Posnet viejo", null, false);
        long oldBox = financialAccount("CAJA2", "Caja vieja", "CASH", createAccount("1.1.1.01.002", "Caja 2", "ASSET"),
                false);

        List<Map<String, Object>> methods = JsonPath.read(staff.get("/api/payment-methods").body(), "$");
        List<Map<String, Object>> accounts = JsonPath.read(staff.get("/api/financial-accounts").body(), "$");

        assertThat(byId(methods, transferMethod)).containsEntry("financialAccountType", "BANK")
                .containsEntry("isActive", true);
        assertThat(byId(methods, walletMethod).get("financialAccountType")).isNull();
        methods.stream().filter(m -> ((Number) m.get("id")).longValue() == oldMethod)
                .forEach(m -> assertThat(m.get("isActive")).isEqualTo(false));
        assertThat(byId(accounts, bank)).containsEntry("accountType", "BANK").containsEntry("isActive", true);
        accounts.stream().filter(a -> ((Number) a.get("id")).longValue() == oldBox)
                .forEach(a -> assertThat(a.get("isActive")).isEqualTo(false));
    }

    @Test
    @DisplayName("Medio de cheque sin sus datos: el medio cheque, o la cartera con un medio sin tipo, responde VALIDATION_ERROR en check")
    void medioDeChequeSinSusDatos() {
        HttpResponse<String> checkExpense = staff.post(URL,
                json(expense("Arreglo", "100", maintenance, checkWallet, checkMethod)));
        HttpResponse<String> checkIncome = staff.post(URL,
                json(income("Donación", "100", donations, checkWallet, checkMethod)));
        HttpResponse<String> walletToChecks = staff.post(URL,
                json(income("Donación", "100", donations, checkWallet, walletMethod)));

        for (HttpResponse<String> response : List.of(checkExpense, checkIncome, walletToChecks)) {
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(fields(response)).contains("check");
        }
        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("Cuenta financiera desactivada al confirmar: responde FINANCIAL_ACCOUNT_INACTIVE y no se registra nada")
    void cuentaFinancieraDesactivadaAlConfirmar() {
        long oldBox = financialAccount("CAJA2", "Caja vieja", "CASH", createAccount("1.1.1.01.002", "Caja 2", "ASSET"),
                false);

        Errors.verify(staff.post(URL, json(expense("Arreglo", "100", maintenance, oldBox, cashMethod))),
                409, "FINANCIAL_ACCOUNT_INACTIVE");
        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("Medio desactivado al confirmar: responde PAYMENT_METHOD_INACTIVE y no se registra nada")
    void medioDesactivadoAlConfirmar() {
        long oldMethod = paymentMethod("OLD", "Efectivo viejo", "CASH", false);

        Errors.verify(staff.post(URL, json(expense("Arreglo", "100", maintenance, cashBox, oldMethod))),
                409, "PAYMENT_METHOD_INACTIVE");
        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("Medio incompatible al confirmar: transferencia a la caja responde ACCOUNT_TYPE_MISMATCH con el tipo admitido; un medio sin tipo acepta la caja")
    void medioIncompatibleAlConfirmar() {
        HttpResponse<String> mismatch = staff.post(URL,
                json(expense("Arreglo", "100", maintenance, cashBox, transferMethod)));
        HttpResponse<String> anyAccount = staff.post(URL,
                json(expense("Arreglo", "100", maintenance, cashBox, walletMethod)));

        Errors.verify(mismatch, 409, "ACCOUNT_TYPE_MISMATCH");
        assertThat((String) JsonPath.read(mismatch.body(), "$.details.expectedType")).isEqualTo("BANK");
        assertThat(anyAccount.statusCode()).as(anyAccount.body()).isEqualTo(201);
        assertThat(count()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    //  Contraparte
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Tercero registrado: el movimiento queda asociado al tercero, sin nombre ocasional")
    void terceroRegistrado() {
        Map<String, Object> body = expense("Arreglo", "100", maintenance, cashBox, cashMethod);
        body.put("thirdPartyId", hardware);

        HttpResponse<String> response = staff.post(URL, json(body));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat((String) JsonPath.read(response.body(), "$.thirdParty.legalName")).isEqualTo("Ferretería Ríos SRL");
        Map<String, Object> row = row(((Number) JsonPath.read(response.body(), "$.id")).longValue());
        assertThat(((Number) row.get("third_party_id")).longValue()).isEqualTo(hardware);
        assertThat(row.get("third_party_name")).isNull();
    }

    @Test
    @DisplayName("Contraparte ocasional: el movimiento queda con el nombre escrito y sin tercero")
    void contraparteOcasional() {
        Map<String, Object> body = income("Venta de rifas", "35000", donations, cashBox, cashMethod);
        body.put("thirdPartyName", "Comisión de padres");

        HttpResponse<String> response = staff.post(URL, json(body));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat((String) JsonPath.read(response.body(), "$.thirdPartyName")).isEqualTo("Comisión de padres");
        assertThat((Object) JsonPath.read(response.body(), "$.thirdParty")).isNull();
        Map<String, Object> row = row(((Number) JsonPath.read(response.body(), "$.id")).longValue());
        assertThat(row.get("third_party_name")).isEqualTo("Comisión de padres");
        assertThat(row.get("third_party_id")).isNull();
    }

    @Test
    @DisplayName("Una sola contraparte: tercero y nombre ocasional a la vez responde VALIDATION_ERROR en thirdPartyName")
    void unaSolaContraparte() {
        Map<String, Object> body = expense("Arreglo", "100", maintenance, cashBox, cashMethod);
        body.put("thirdPartyId", hardware);
        body.put("thirdPartyName", "Ferretería de la esquina");

        HttpResponse<String> response = staff.post(URL, json(body));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(fields(response)).contains("thirdPartyName");
        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("Sin contraparte: sin tercero ni nombre se registra igual")
    void sinContraparte() {
        HttpResponse<String> response = staff.post(URL,
                json(expense("Compra de lavandina", "2300", maintenance, cashBox, cashMethod)));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        Map<String, Object> row = row(((Number) JsonPath.read(response.body(), "$.id")).longValue());
        assertThat(row.get("third_party_id")).isNull();
        assertThat(row.get("third_party_name")).isNull();
    }

    @Test
    @DisplayName("Tercero desactivado al confirmar: responde THIRD_PARTY_INACTIVE; uno inexistente, VALIDATION_ERROR en thirdPartyId")
    void terceroDesactivadoAlConfirmar() {
        long old = thirdParty("Pinturería Sur", null, false);
        Map<String, Object> inactive = expense("Arreglo", "100", maintenance, cashBox, cashMethod);
        inactive.put("thirdPartyId", old);
        Map<String, Object> ghost = expense("Arreglo", "100", maintenance, cashBox, cashMethod);
        ghost.put("thirdPartyId", 99999);

        Errors.verify(staff.post(URL, json(inactive)), 409, "THIRD_PARTY_INACTIVE");
        HttpResponse<String> ghostResponse = staff.post(URL, json(ghost));
        Errors.verify(ghostResponse, 400, "VALIDATION_ERROR");
        assertThat(fields(ghostResponse)).contains("thirdPartyId");
        assertThat(count()).isZero();
    }

    // ------------------------------------------------------------------
    //  Comprobante del proveedor
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Comprobante opcional: con tipo, número y fecha quedan guardados; sin comprobante, vacíos; incompleto, VALIDATION_ERROR")
    void comprobanteOpcional() {
        Map<String, Object> with = expense("Arreglo", "100", maintenance, cashBox, cashMethod);
        with.put("document", document("FACTURA_C", "0001-00000457", today.minusDays(2)));
        Map<String, Object> partial = expense("Arreglo", "100", maintenance, cashBox, cashMethod);
        partial.put("document", document("TICKET", null, today));

        HttpResponse<String> withResponse = staff.post(URL, json(with));
        HttpResponse<String> withoutResponse = staff.post(URL, json(expense("Arreglo", "100", maintenance, cashBox,
                cashMethod)));
        HttpResponse<String> partialResponse = staff.post(URL, json(partial));

        assertThat(withResponse.statusCode()).as(withResponse.body()).isEqualTo(201);
        assertThat((String) JsonPath.read(withResponse.body(), "$.document.type")).isEqualTo("FACTURA_C");
        Map<String, Object> withRow = row(((Number) JsonPath.read(withResponse.body(), "$.id")).longValue());
        assertThat(withRow.get("document_type")).isEqualTo("FACTURA_C");
        assertThat(withRow.get("document_number")).isEqualTo("0001-00000457");
        assertThat(withRow.get("document_date").toString()).isEqualTo(today.minusDays(2).toString());

        assertThat(withoutResponse.statusCode()).as(withoutResponse.body()).isEqualTo(201);
        assertThat((Object) JsonPath.read(withoutResponse.body(), "$.document")).isNull();
        Map<String, Object> withoutRow = row(((Number) JsonPath.read(withoutResponse.body(), "$.id")).longValue());
        assertThat(withoutRow.get("document_type")).isNull();
        assertThat(withoutRow.get("document_number")).isNull();
        assertThat(withoutRow.get("document_date")).isNull();

        Errors.verify(partialResponse, 400, "VALIDATION_ERROR");
        assertThat(fields(partialResponse)).contains("document.number");
        assertThat(count()).isEqualTo(2);
    }

    @Test
    @DisplayName("Fecha del comprobante posterior: un comprobante posterior al gasto responde DOCUMENT_DATE_AFTER_TRANSACTION; del mismo día se registra")
    void fechaDelComprobantePosterior() {
        Map<String, Object> after = expense("Arreglo", "100", maintenance, cashBox, cashMethod);
        after.put("date", today.minusDays(1).toString());
        after.put("document", document("FACTURA_B", "0003-00000001", today));
        Map<String, Object> sameDay = expense("Arreglo", "100", maintenance, cashBox, cashMethod);
        sameDay.put("date", today.minusDays(1).toString());
        sameDay.put("document", document("FACTURA_B", "0003-00000002", today.minusDays(1)));

        Errors.verify(staff.post(URL, json(after)), 400, "DOCUMENT_DATE_AFTER_TRANSACTION");
        assertThat(count()).isZero();
        assertThat(staff.post(URL, json(sameDay)).statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("Ingreso sin comprobante de proveedor: un ingreso con comprobante responde VALIDATION_ERROR en document")
    void ingresoSinComprobanteDeProveedor() {
        Map<String, Object> body = income("Donación", "100", donations, cashBox, cashMethod);
        body.put("document", document("RECIBO", "0001-00000010", today));

        HttpResponse<String> response = staff.post(URL, json(body));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(fields(response)).contains("document");
        assertThat(count()).isZero();
    }

    // ------------------------------------------------------------------
    //  Lo que no toca, permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("No cubre cargos: un ingreso de una persona socia deja sus cargos pendientes y no crea ningún cobro")
    void noCubreCargos() {
        long member = member("Juana", "Peralta");
        long pending = charge(member, "8500");
        long asThirdParty = jdbc.queryForObject("INSERT INTO third_parties (legal_name, person_id, is_active) "
                + "VALUES ('Juana Peralta', ?, true) RETURNING id", Long.class, personOf(member));
        Map<String, Object> body = income("Aporte para el viaje del equipo", "8500", donations, cashBox, cashMethod);
        body.put("thirdPartyId", asThirdParty);

        HttpResponse<String> response = staff.post(URL, json(body));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT status::text FROM charges WHERE id = ?", String.class, pending))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT payment_id FROM charges WHERE id = ?", Long.class, pending)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments", Integer.class)).isZero();
    }

    @Test
    @DisplayName("Secretaría, administrador y contador: los tres registran y leen las listas de la pantalla; portero y cobrador reciben FORBIDDEN")
    void permisos() {
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("portero@gmail.com", PASSWORD_HASH, true, "GATEKEEPER");
        data.createUser("cobrador@gmail.com", PASSWORD_HASH, true, "COLLECTOR");
        String body = json(expense("Arreglo", "100", maintenance, cashBox, cashMethod));

        for (String email : List.of("admin@gmail.com", "contador@gmail.com")) {
            Client client = loggedIn(email);
            HttpResponse<String> response = client.post(URL, body);
            assertThat(response.statusCode()).as(email + " " + response.body()).isEqualTo(201);
            for (String list : List.of("/api/accounts", "/api/financial-accounts", "/api/payment-methods",
                    "/api/third-parties")) {
                assertThat(client.get(list).statusCode()).as(email + " " + list).isEqualTo(200);
            }
        }
        for (String email : List.of("portero@gmail.com", "cobrador@gmail.com")) {
            Errors.verify(loggedIn(email).post(URL, body), 403, "FORBIDDEN");
        }
        assertThat(count()).isEqualTo(2);
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no se registra nada")
    void sinSesion() {
        Errors.verify(new Client(port).post(URL, json(expense("Arreglo", "100", maintenance, cashBox, cashMethod))),
                401, "UNAUTHENTICATED");
        assertThat(count()).isZero();
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private Map<String, Object> expense(String description, String amount, long account, long financial, long method) {
        return body("EXPENSE", description, amount, account, financial, method);
    }

    private Map<String, Object> income(String description, String amount, long account, long financial, long method) {
        return body("INCOME", description, amount, account, financial, method);
    }

    /** Un pedido completo con la fecha de hoy y sin contraparte ni comprobante. */
    private Map<String, Object> body(String direction, String description, String amount, long account,
                                     long financial, long method) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("direction", direction);
        body.put("date", today.toString());
        body.put("description", description);
        body.put("amount", new BigDecimal(amount));
        body.put("resultAccountId", account);
        body.put("financialAccountId", financial);
        body.put("paymentMethodId", method);
        body.put("thirdPartyId", null);
        body.put("thirdPartyName", null);
        body.put("document", null);
        return body;
    }

    private static Map<String, Object> document(String type, String number, LocalDate date) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("type", type);
        document.put("number", number);
        document.put("date", date == null ? null : date.toString());
        return document;
    }

    private static String json(Map<String, Object> body) {
        try {
            return JSON.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> fields(HttpResponse<String> response) {
        return JsonPath.read(response.body(), "$.details.fields");
    }

    private static BigDecimal amount(String body, String path) {
        return new BigDecimal(JsonPath.read(body, path).toString());
    }

    private void assertInvalidAccount(Map<String, Object> body, String reason) {
        HttpResponse<String> response = staff.post(URL, json(body));
        Errors.verify(response, 409, "INVALID_ACCOUNT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo(reason);
    }

    private Map<String, Object> byId(List<Map<String, Object>> list, long id) {
        List<Map<String, Object>> found = list.stream().filter(e -> ((Number) e.get("id")).longValue() == id).toList();
        assertThat(found).as("el elemento %d en la respuesta", id).hasSize(1);
        return found.get(0);
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("SELECT ct.*, ct.direction::text AS direction, ct.status::text AS status, "
                + "ct.document_type::text AS document_type FROM cash_transactions ct WHERE id = ?", id);
    }

    private int count() {
        return jdbc.queryForObject("SELECT count(*) FROM cash_transactions", Integer.class);
    }

    private long userId(String email) {
        return jdbc.queryForObject("SELECT id FROM users WHERE lower(email) = ?", Long.class, email);
    }

    private long createAccount(String numberCode, String name, String type) {
        return account(numberCode, name, type, true, true);
    }

    private long account(String numberCode, String name, String type, boolean postable, boolean active) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, ?::account_type, ?, ?) RETURNING id", Long.class, numberCode, name, type, postable,
                active);
    }

    private long financialAccount(String code, String name, String type, long accountId, boolean active) {
        return jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id, is_active) "
                + "VALUES (?, ?, ?::financial_account_type, ?, ?) RETURNING id", Long.class, code, name, type, accountId,
                active);
    }

    private long paymentMethod(String code, String name, String accountType, boolean active) {
        return jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type, is_active) "
                + "VALUES (?, ?, ?::financial_account_type, ?) RETURNING id", Long.class, code, name, accountType, active);
    }

    private long thirdParty(String legalName, String taxId, boolean active) {
        return jdbc.queryForObject("INSERT INTO third_parties (legal_name, tax_id, is_active) VALUES (?, ?, ?) "
                + "RETURNING id", Long.class, legalName, taxId, active);
    }

    private long member(String firstName, String lastName) {
        long incomeAccount = createAccount("4.1.1.01.001", "Cuotas sociales", "INCOME");
        long category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, incomeAccount);
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date) "
                + "VALUES (?, ?, DATE '1985-04-10') RETURNING id", Long.class, firstName, lastName);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                + "VALUES (?, 6801, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person, category);
    }

    private long personOf(long memberId) {
        return jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
    }

    /** Un cargo pendiente del mes en curso, reclamado al propio socio. */
    private long charge(long memberId, String amount) {
        YearMonth month = YearMonth.from(today);
        long incomeAccount = jdbc.queryForObject("SELECT id FROM accounts WHERE number_code = '4.1.1.01.001'", Long.class);
        long concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VARIOS', 'Varios', ?) RETURNING id", Long.class, incomeAccount);
        long period = jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) "
                + "RETURNING id", Long.class, month.getYear(), month.getMonthValue(), Date.valueOf(month.atDay(10)));
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'OTHER', ?, 'Cuota del mes', ?, ?, 'PENDING') RETURNING id", Long.class, period,
                memberId, personOf(memberId), concept, new BigDecimal(amount), incomeAccount);
    }
}
