package ar.org.centroblancoynegro.gestion.evaluacion.us51;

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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-51 · Registrar el cobro de un socio.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador. Después de cada
 * cobro miran la base para confirmar qué quedó guardado.
 * El contador de la serie de secretaría arranca en 1240, así el primer
 * recibo de cada test es el S-001241.
 * Quitar un cargo, la previa, la fecha por defecto y el recibo en pantalla
 * son de la pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-51 · Registrar el cobro de un socio")
class US51RegistrarCobroTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/payments";

    private static final String BLOCK = "us51_block_paid";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    LocalDate today;

    long category;

    long incomeAccount;

    /** Concepto esporádico del que salen los cargos de prueba. */
    long concept;

    long cashMethod;

    long transferMethod;

    long walletMethod;

    long cashBox;

    long bank;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cargos, pagos, débitos, correos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billing_periods, billable_concepts, "
                + "payment_methods, financial_accounts, accounting_periods, email_deliveries "
                + "RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name, last_desk_receipt_number, last_collector_receipt_number, "
                + "last_income_receipt_number) VALUES (1, 'Centro Blanco y Negro', 1240, 0, 0) "
                + "ON CONFLICT (id) DO UPDATE SET last_desk_receipt_number = 1240, last_collector_receipt_number = 0, "
                + "last_income_receipt_number = 0, special_price_default_category = NULL, enrollment_concept_id = NULL");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = userId("secretaria@gmail.com");
        staff = loggedIn("secretaria@gmail.com");
        nextMemberNumber = 5100;

        incomeAccount = createAccount("4.1.1.01.001", "Cuotas sociales", "INCOME");
        category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo mayor', true, ?) RETURNING id", Long.class, incomeAccount);
        concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'CUOTA', 'Cuota', ?) RETURNING id", Long.class, incomeAccount);
        cashBox = financialAccount("CAJA", "Caja sede", "CASH", createAccount("1.1.1.01.001", "Caja", "ASSET"), true);
        bank = financialAccount("BNA", "Banco Nación cta. cte.", "BANK",
                createAccount("1.1.1.02.001", "Banco Nación", "ASSET"), true);
        cashMethod = paymentMethod("CASH", "Efectivo", "CASH", true);
        transferMethod = paymentMethod("TRANSFER", "Transferencia", "BANK", true);
        walletMethod = paymentMethod("MP", "Mercado Pago", null, true);
    }

    @AfterEach
    void dropBlock() {
        jdbc.execute("ALTER TABLE charges DROP CONSTRAINT IF EXISTS " + BLOCK);
    }

    // ------------------------------------------------------------------
    //  Qué se cobra
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cobro válido: queda el pago con su recibo, el total, quién lo cobró, y los cargos pagados")
    void cobroValido() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), "juana.peralta@gmail.com");
        long person = personOf(member);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long april = charge(member, YearMonth.of(2026, 4), "Natación · Pre-competitivo - Abril 2026", "12000.50");

        HttpResponse<String> response = staff.post(URL, request(member, List.of(march, april), person, transferMethod,
                bank, today));

        assertThat(response.statusCode()).isEqualTo(201);
        String body = response.body();
        long id = ((Number) JsonPath.read(body, "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith(URL + "/" + id));
        assertThat((String) JsonPath.read(body, "$.receiptNumber")).isEqualTo("S-001241");
        assertThat(new BigDecimal(JsonPath.read(body, "$.totalAmount").toString())).isEqualByComparingTo("20500.50");
        assertThat(((Number) JsonPath.read(body, "$.payer.id")).longValue()).isEqualTo(person);
        assertThat(((Number) JsonPath.read(body, "$.paymentMethod.id")).longValue()).isEqualTo(transferMethod);
        assertThat(((Number) JsonPath.read(body, "$.financialAccount.id")).longValue()).isEqualTo(bank);
        assertThat((List<Integer>) JsonPath.read(body, "$.charges[*].id"))
                .containsExactlyInAnyOrder((int) march, (int) april);

        Map<String, Object> payment = jdbc.queryForMap("SELECT * FROM payments WHERE id = ?", id);
        assertThat(payment.get("receipt_number")).isEqualTo("S-001241");
        assertThat(new BigDecimal(payment.get("total_amount").toString())).isEqualByComparingTo("20500.50");
        assertThat(payment.get("paid_on").toString()).isEqualTo(today.toString());
        assertThat(((Number) payment.get("payer_person_id")).longValue()).isEqualTo(person);
        assertThat(((Number) payment.get("payment_method_id")).longValue()).isEqualTo(transferMethod);
        assertThat(((Number) payment.get("financial_account_id")).longValue()).isEqualTo(bank);
        for (long charge : List.of(march, april)) {
            Map<String, Object> row = chargeRow(charge);
            assertThat(row.get("status")).isEqualTo("PAID");
            assertThat(((Number) row.get("payment_id")).longValue()).isEqualTo(id);
        }
    }

    @Test
    @DisplayName("Quién lo cobró: el pago queda registrado a nombre del usuario que lo confirmó")
    void quienLoCobro() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");

        HttpResponse<String> response = staff.post(URL, request(member, List.of(march), personOf(member), cashMethod,
                cashBox, today));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(jdbc.queryForObject("SELECT received_by_user_id FROM payments WHERE id = ?", Long.class, id))
                .isEqualTo(staffUser);
    }

    @Test
    @DisplayName("Solo pendientes: los pendientes no traen pagados ni anulados, y cobrar un anulado responde CHARGE_NOT_PENDING")
    void soloPendientes() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long pending = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long cancelled = charge(member, YearMonth.of(2026, 4), "Cuota societaria - Abril 2026", "8500.00");
        jdbc.update("UPDATE charges SET status = 'CANCELLED', cancelled_on = ?, cancelled_reason = 'Error' WHERE id = ?",
                Date.valueOf(today), cancelled);

        List<Integer> ids = JsonPath.read(staff.get(pendingUrl(member)).body(), "$.items[*].id");
        HttpResponse<String> response = staff.post(URL, request(member, List.of(cancelled), personOf(member), cashMethod,
                cashBox, today));

        assertThat(ids).containsExactly((int) pending);
        Errors.verify(response, 409, "CHARGE_NOT_PENDING");
        assertThat((List<Integer>) JsonPath.read(response.body(), "$.details.chargeIds")).containsExactly((int) cancelled);
        assertThat(count("payments")).isZero();
    }

    @Test
    @DisplayName("Sin repetir: el mismo cargo dos veces en el pedido responde VALIDATION_ERROR")
    void sinRepetir() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");

        Errors.verify(staff.post(URL, request(member, List.of(march, march), personOf(member), cashMethod, cashBox, today)),
                400, "VALIDATION_ERROR");
        assertThat(count("payments")).isZero();
    }

    @Test
    @DisplayName("Cualquier mes y los otros cargos: se cobra abril y siguen pendientes marzo y mayo")
    void cualquierMes() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long april = charge(member, YearMonth.of(2026, 4), "Cuota societaria - Abril 2026", "8500.00");
        long may = charge(member, YearMonth.of(2026, 5), "Cuota societaria - Mayo 2026", "8500.00");

        HttpResponse<String> response = staff.post(URL, request(member, List.of(april), personOf(member), cashMethod,
                cashBox, today));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRow(april).get("status")).isEqualTo("PAID");
        assertThat(chargeRow(march).get("status")).isEqualTo("PENDING");
        assertThat(chargeRow(march).get("payment_id")).isNull();
        assertThat(chargeRow(may).get("status")).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("Socio dado de baja: se le cobran sus pendientes y sigue dado de baja")
    void socioDadoDeBaja() {
        long member = createMember("Ana", "Ríos", LocalDate.of(1988, 9, 9), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        jdbc.update("UPDATE members SET status = 'INACTIVE', left_on = DATE '2026-06-30' WHERE id = ?", member);

        HttpResponse<String> response = staff.post(URL, request(member, List.of(march), personOf(member), cashMethod,
                cashBox, today));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRow(march).get("status")).isEqualTo("PAID");
        Map<String, Object> row = jdbc.queryForMap("SELECT status::text AS status, left_on FROM members WHERE id = ?",
                member);
        assertThat(row.get("status")).isEqualTo("INACTIVE");
        assertThat(row.get("left_on").toString()).isEqualTo("2026-06-30");
    }

    @Test
    @DisplayName("Al menos un cargo: sin cargos responde VALIDATION_ERROR")
    void alMenosUnCargo() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");

        Errors.verify(staff.post(URL, request(member, List.of(), personOf(member), cashMethod, cashBox, today)),
                400, "VALIDATION_ERROR");
        assertThat(count("payments")).isZero();
    }

    @Test
    @DisplayName("Total calculado: el total es la suma de los cargos, aunque la pantalla mande otro")
    void totalCalculado() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long april = charge(member, YearMonth.of(2026, 4), "Cuota societaria - Abril 2026", "9100.25");
        String body = request(member, List.of(march, april), personOf(member), cashMethod, cashBox, today)
                .replaceFirst("\\}$", ", \"totalAmount\": 1}");

        HttpResponse<String> response = staff.post(URL, body);

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(new BigDecimal(jdbc.queryForObject("SELECT total_amount FROM payments WHERE id = ?", BigDecimal.class,
                id).toString())).isEqualByComparingTo("17600.25");
    }

    @Test
    @DisplayName("Cargo cobrado mientras tanto: si uno ya está pagado se rechaza todo, informando cuál, sin pago ni número")
    void cargoCobradoMientrasTanto() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long april = charge(member, YearMonth.of(2026, 4), "Cuota societaria - Abril 2026", "8500.00");
        long other = jdbc.queryForObject("INSERT INTO payments (receipt_number, payment_method_id, financial_account_id, "
                + "paid_on, total_amount) VALUES ('S-000999', ?, ?, ?, 8500) RETURNING id", Long.class,
                cashMethod, cashBox, Date.valueOf(today));
        jdbc.update("UPDATE charges SET status = 'PAID', payment_id = ? WHERE id = ?", other, april);

        HttpResponse<String> response = staff.post(URL, request(member, List.of(march, april), personOf(member),
                cashMethod, cashBox, today));

        Errors.verify(response, 409, "CHARGE_NOT_PENDING");
        assertThat((List<Integer>) JsonPath.read(response.body(), "$.details.chargeIds")).containsExactly((int) april);
        assertThat(count("payments")).isEqualTo(1);
        assertThat(chargeRow(march).get("status")).isEqualTo("PENDING");
        assertThat(deskCounter()).isEqualTo(1240);
    }

    @Test
    @DisplayName("Cargo en un lote de débito presentado: figura en débito y cobrarlo responde CHARGE_IN_DEBIT")
    void cargoEnUnLotePresentado() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long april = charge(member, YearMonth.of(2026, 4), "Cuota societaria - Abril 2026", "8500.00");
        debit(member, YearMonth.of(2026, 4), april, "PRESENTED", "PENDING");

        List<Map<String, Object>> items = JsonPath.read(staff.get(pendingUrl(member)).body(), "$.items");
        HttpResponse<String> response = staff.post(URL, request(member, List.of(march, april), personOf(member),
                cashMethod, cashBox, today));

        assertThat(byId(items, april).get("inDebit")).isEqualTo(true);
        assertThat(byId(items, march).get("inDebit")).isEqualTo(false);
        Errors.verify(response, 409, "CHARGE_IN_DEBIT");
        assertThat((List<Integer>) JsonPath.read(response.body(), "$.details.chargeIds")).containsExactly((int) april);
        assertThat(count("payments")).isZero();
        assertThat(chargeRow(march).get("status")).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("Lote ya procesado: un cargo rechazado por el débito o en un lote en borrador se cobra normalmente")
    void loteYaProcesado() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long april = charge(member, YearMonth.of(2026, 4), "Cuota societaria - Abril 2026", "8500.00");
        debit(member, YearMonth.of(2026, 3), march, "PROCESSED", "REJECTED");
        debit(member, YearMonth.of(2026, 4), april, "DRAFT", "PENDING");

        List<Map<String, Object>> items = JsonPath.read(staff.get(pendingUrl(member)).body(), "$.items");
        HttpResponse<String> response = staff.post(URL, request(member, List.of(march, april), personOf(member),
                cashMethod, cashBox, today));

        assertThat(items).allSatisfy(i -> assertThat(i.get("inDebit")).isEqualTo(false));
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(chargeRow(march).get("status")).isEqualTo("PAID");
        assertThat(chargeRow(april).get("status")).isEqualTo("PAID");
    }

    // ------------------------------------------------------------------
    //  Quién pagó
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Socio adulto: el pagador sugerido es el propio socio")
    void socioAdulto() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");

        String body = staff.get(pendingUrl(member)).body();

        assertThat(((Number) JsonPath.read(body, "$.suggestedPayer.id")).longValue()).isEqualTo(personOf(member));
        assertThat((String) JsonPath.read(body, "$.suggestedPayer.lastName")).isEqualTo("Peralta");
    }

    @Test
    @DisplayName("Socio menor: el pagador sugerido es su responsable primario, no el otro responsable")
    void socioMenor() {
        long member = createMember("Tomás", "Domínguez", today.minusYears(12), null);
        charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        guardian(member, createPerson("Marcelo", "Domínguez", null), false);
        long primary = createPerson("Gabriela", "Bianchi", null);
        guardian(member, primary, true);

        String body = staff.get(pendingUrl(member)).body();

        assertThat(((Number) JsonPath.read(body, "$.suggestedPayer.id")).longValue()).isEqualTo(primary);
    }

    @Test
    @DisplayName("Menor sin responsable primario: no hay pagador sugerido y el pago se registra sin pagador")
    void menorSinResponsablePrimario() {
        long member = createMember("Tomás", "Domínguez", today.minusYears(12), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        guardian(member, createPerson("Marcelo", "Domínguez", null), false);

        String body = staff.get(pendingUrl(member)).body();
        HttpResponse<String> response = staff.post(URL, request(member, List.of(march), null, cashMethod, cashBox, today));

        assertThat((Object) JsonPath.read(body, "$.suggestedPayer")).isNull();
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat((Object) JsonPath.read(response.body(), "$.payer")).isNull();
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(jdbc.queryForObject("SELECT payer_person_id FROM payments WHERE id = ?", Long.class, id)).isNull();
    }

    @Test
    @DisplayName("Pagar por otro: el pago queda a nombre de otra persona o sin pagador, como se confirmó")
    void pagarPorOtro() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long april = charge(member, YearMonth.of(2026, 4), "Cuota societaria - Abril 2026", "8500.00");
        long uncle = createPerson("Raúl", "Peralta", null);

        HttpResponse<String> byOther = staff.post(URL, request(member, List.of(march), uncle, cashMethod, cashBox, today));
        HttpResponse<String> nobody = staff.post(URL, request(member, List.of(april), null, cashMethod, cashBox, today));

        assertThat(byOther.statusCode()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT payer_person_id FROM payments WHERE id = ?", Long.class,
                ((Number) JsonPath.read(byOther.body(), "$.id")).longValue())).isEqualTo(uncle);
        assertThat(nobody.statusCode()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT payer_person_id FROM payments WHERE id = ?", Long.class,
                ((Number) JsonPath.read(nobody.body(), "$.id")).longValue())).isNull();
    }

    @Test
    @DisplayName("Los cargos no cambian de dueño: pagado por otro, el cargo sigue del socio y reclamado a la misma persona")
    void losCargosNoCambianDeDueno() {
        long member = createMember("Tomás", "Domínguez", today.minusYears(12), null);
        long primary = createPerson("Gabriela", "Bianchi", null);
        guardian(member, primary, true);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        jdbc.update("UPDATE charges SET billed_to_person_id = ? WHERE id = ?", primary, march);
        long grandfather = createPerson("Raúl", "Domínguez", null);

        assertThat(staff.post(URL, request(member, List.of(march), grandfather, cashMethod, cashBox, today)).statusCode())
                .isEqualTo(201);

        Map<String, Object> row = chargeRow(march);
        assertThat(((Number) row.get("member_id")).longValue()).isEqualTo(member);
        assertThat(((Number) row.get("billed_to_person_id")).longValue()).isEqualTo(primary);
    }

    // ------------------------------------------------------------------
    //  Fecha
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Fecha anterior: en un mes contable abierto, sin registro o con registro no cerrado, se guarda esa fecha")
    void fechaAnterior() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long april = charge(member, YearMonth.of(2026, 4), "Cuota societaria - Abril 2026", "8500.00");
        LocalDate lastMonth = today.minusMonths(1).withDayOfMonth(5);
        LocalDate twoMonthsAgo = today.minusMonths(2).withDayOfMonth(5);
        jdbc.update("INSERT INTO accounting_periods (year, month, is_closed) VALUES (?, ?, false)",
                twoMonthsAgo.getYear(), twoMonthsAgo.getMonthValue());

        HttpResponse<String> withoutRow = staff.post(URL, request(member, List.of(march), null, cashMethod, cashBox,
                lastMonth));
        HttpResponse<String> openRow = staff.post(URL, request(member, List.of(april), null, cashMethod, cashBox,
                twoMonthsAgo));

        assertThat(withoutRow.statusCode()).isEqualTo(201);
        assertThat(paidOn(withoutRow)).isEqualTo(lastMonth.toString());
        assertThat(openRow.statusCode()).isEqualTo(201);
        assertThat(paidOn(openRow)).isEqualTo(twoMonthsAgo.toString());
    }

    @Test
    @DisplayName("Fecha futura: con fecha de mañana responde FUTURE_PAYMENT_DATE y no se registra nada")
    void fechaFutura() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");

        Errors.verify(staff.post(URL, request(member, List.of(march), null, cashMethod, cashBox, today.plusDays(1))),
                400, "FUTURE_PAYMENT_DATE");
        assertThat(count("payments")).isZero();
        assertThat(chargeRow(march).get("status")).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("Mes contable cerrado: una fecha en un mes cerrado responde ACCOUNTING_PERIOD_CLOSED con el mes")
    void mesContableCerrado() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        LocalDate closed = today.minusMonths(1).withDayOfMonth(20);
        jdbc.update("INSERT INTO accounting_periods (year, month, is_closed, closed_at) VALUES (?, ?, true, now())",
                closed.getYear(), closed.getMonthValue());

        HttpResponse<String> response = staff.post(URL, request(member, List.of(march), null, cashMethod, cashBox, closed));

        Errors.verify(response, 409, "ACCOUNTING_PERIOD_CLOSED");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.year")).intValue()).isEqualTo(closed.getYear());
        assertThat(((Number) JsonPath.read(response.body(), "$.details.month")).intValue())
                .isEqualTo(closed.getMonthValue());
        assertThat(count("payments")).isZero();
        assertThat(deskCounter()).isEqualTo(1240);
    }

    // ------------------------------------------------------------------
    //  Medio y cuenta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo activos y cuentas según el medio: los medios traen si están activos y qué tipo de cuenta admiten")
    void mediosDePago() {
        long inactive = paymentMethod("DEBIT", "Débito automático", "BANK", false);

        List<Map<String, Object>> methods = JsonPath.read(staff.get("/api/payment-methods").body(), "$");

        assertThat(byId(methods, transferMethod).get("financialAccountType")).isEqualTo("BANK");
        assertThat(byId(methods, transferMethod).get("isActive")).isEqualTo(true);
        assertThat(byId(methods, walletMethod).get("financialAccountType")).isNull();
        methods.stream().filter(m -> ((Number) m.get("id")).longValue() == inactive)
                .forEach(m -> assertThat(m.get("isActive")).isEqualTo(false));
    }

    @Test
    @DisplayName("Desactivado mientras tanto: un medio o una cuenta inactivos responden su código y no se registra nada")
    void desactivadoMientrasTanto() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long oldMethod = paymentMethod("OLD", "Posnet viejo", null, false);
        long oldBox = financialAccount("CAJA2", "Caja vieja", "CASH", createAccount("1.1.1.01.002", "Caja 2", "ASSET"),
                false);

        Errors.verify(staff.post(URL, request(member, List.of(march), null, oldMethod, cashBox, today)),
                409, "PAYMENT_METHOD_INACTIVE");
        Errors.verify(staff.post(URL, request(member, List.of(march), null, cashMethod, oldBox, today)),
                409, "FINANCIAL_ACCOUNT_INACTIVE");
        assertThat(count("payments")).isZero();
    }

    @Test
    @DisplayName("Medio y cuenta incompatibles: transferencia a la caja responde ACCOUNT_TYPE_MISMATCH; un medio sin tipo acepta cualquiera")
    void medioYCuentaIncompatibles() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");

        HttpResponse<String> mismatch = staff.post(URL, request(member, List.of(march), null, transferMethod, cashBox,
                today));
        HttpResponse<String> anyAccount = staff.post(URL, request(member, List.of(march), null, walletMethod, cashBox,
                today));

        Errors.verify(mismatch, 409, "ACCOUNT_TYPE_MISMATCH");
        assertThat((String) JsonPath.read(mismatch.body(), "$.details.expectedType")).isEqualTo("BANK");
        assertThat(anyAccount.statusCode()).isEqualTo(201);
    }

    // ------------------------------------------------------------------
    //  Número de recibo
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Serie de secretaría y correlativo: dos cobros reciben S-001241 y S-001242, y el contador avanza")
    void serieDeSecretariaCorrelativo() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long april = charge(member, YearMonth.of(2026, 4), "Cuota societaria - Abril 2026", "8500.00");

        HttpResponse<String> first = staff.post(URL, request(member, List.of(march), null, cashMethod, cashBox, today));
        HttpResponse<String> second = staff.post(URL, request(member, List.of(april), null, cashMethod, cashBox, today));

        assertThat((String) JsonPath.read(first.body(), "$.receiptNumber")).isEqualTo("S-001241");
        assertThat((String) JsonPath.read(second.body(), "$.receiptNumber")).isEqualTo("S-001242");
        assertThat(deskCounter()).isEqualTo(1242);
    }

    @Test
    @DisplayName("Series independientes: con el C-000100 de un cobrador ya emitido, secretaría emite su S-000100")
    void seriesIndependientes() {
        jdbc.update("UPDATE club_settings SET last_desk_receipt_number = 99, last_collector_receipt_number = 100");
        jdbc.update("INSERT INTO payments (receipt_number, payment_method_id, financial_account_id, paid_on, total_amount) "
                + "VALUES ('C-000100', ?, ?, ?, 5000)", cashMethod, cashBox, Date.valueOf(today));
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");

        HttpResponse<String> response = staff.post(URL, request(member, List.of(march), null, cashMethod, cashBox, today));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat((String) JsonPath.read(response.body(), "$.receiptNumber")).isEqualTo("S-000100");
        assertThat(jdbc.queryForObject("SELECT last_collector_receipt_number FROM club_settings", Long.class))
                .isEqualTo(100);
    }

    @Test
    @DisplayName("Cobros simultáneos: dos cobros confirmados a la vez reciben números distintos y consecutivos")
    void cobrosSimultaneos() throws Exception {
        long first = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long second = createMember("Luis", "Medina", LocalDate.of(1988, 5, 1), null);
        long a = charge(first, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long b = charge(second, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        Client other = loggedIn("secretaria@gmail.com");
        CountDownLatch start = new CountDownLatch(1);

        CompletableFuture<HttpResponse<String>> one = CompletableFuture.supplyAsync(() -> {
            await(start);
            return staff.post(URL, request(first, List.of(a), null, cashMethod, cashBox, today));
        });
        CompletableFuture<HttpResponse<String>> two = CompletableFuture.supplyAsync(() -> {
            await(start);
            return other.post(URL, request(second, List.of(b), null, cashMethod, cashBox, today));
        });
        start.countDown();

        List<HttpResponse<String>> responses = List.of(one.get(), two.get());
        assertThat(responses).allSatisfy(r -> assertThat(r.statusCode()).isEqualTo(201));
        assertThat(responses.stream().map(r -> (String) JsonPath.read(r.body(), "$.receiptNumber"))
                .collect(Collectors.toList())).containsExactlyInAnyOrder("S-001241", "S-001242");
    }

    // ------------------------------------------------------------------
    //  Registro
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Recibo por correo: al pagador, si no tiene al socio, y si ninguno tiene no se encola y el pago entra igual")
    void reciboPorCorreo() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), "juana.peralta@gmail.com");
        long noEmail = createMember("Luis", "Medina", LocalDate.of(1988, 5, 1), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long april = charge(member, YearMonth.of(2026, 4), "Cuota societaria - Abril 2026", "8500.00");
        long luis = charge(noEmail, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long payer = createPerson("Raúl", "Peralta", "raul.peralta@gmail.com");
        long payerWithoutEmail = createPerson("Marta", "Peralta", null);

        HttpResponse<String> toPayer = staff.post(URL, request(member, List.of(march), payer, cashMethod, cashBox, today));
        HttpResponse<String> toMember = staff.post(URL, request(member, List.of(april), payerWithoutEmail, cashMethod,
                cashBox, today));
        HttpResponse<String> toNobody = staff.post(URL, request(noEmail, List.of(luis), null, cashMethod, cashBox, today));

        assertThat((String) JsonPath.read(toPayer.body(), "$.emailedTo")).isEqualTo("raul.peralta@gmail.com");
        assertThat((String) JsonPath.read(toMember.body(), "$.emailedTo")).isEqualTo("juana.peralta@gmail.com");
        assertThat(toNobody.statusCode()).isEqualTo(201);
        assertThat((Object) JsonPath.read(toNobody.body(), "$.emailedTo")).isNull();
        List<Map<String, Object>> emails = jdbc.queryForList(
                "SELECT to_address, template, status::text AS status, payment_id FROM email_deliveries ORDER BY id");
        assertThat(emails).extracting(e -> e.get("to_address"))
                .containsExactly("raul.peralta@gmail.com", "juana.peralta@gmail.com");
        assertThat(emails).allSatisfy(e -> {
            assertThat(e.get("template")).isEqualTo("RECEIPT");
            assertThat(e.get("status")).isEqualTo("PENDING");
        });
        assertThat(((Number) emails.get(0).get("payment_id")).longValue())
                .isEqualTo(((Number) JsonPath.read(toPayer.body(), "$.id")).longValue());
    }

    // ------------------------------------------------------------------
    //  Lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Atomicidad: si falla al marcar el segundo cargo, no queda el pago, ni cargos pagados, ni número consumido")
    void atomicidad() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long april = charge(member, YearMonth.of(2026, 4), "Cuota societaria - Abril 2026", "8500.00");
        jdbc.execute("ALTER TABLE charges ADD CONSTRAINT " + BLOCK + " CHECK (id <> " + april
                + " OR status <> 'PAID') NOT VALID");

        HttpResponse<String> response = staff.post(URL, request(member, List.of(march, april), null, cashMethod, cashBox,
                today));

        assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
        assertThat(count("payments")).isZero();
        assertThat(chargeRow(march).get("status")).isEqualTo("PENDING");
        assertThat(deskCounter()).isEqualTo(1240);
        assertThat(count("email_deliveries")).isZero();
    }

    @Test
    @DisplayName("Importes intactos y no emite cargos: el cargo cobrado conserva importe, descripción y período")
    void importesIntactos() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        Map<String, Object> before = chargeRow(march);
        int charges = count("charges");

        assertThat(staff.post(URL, request(member, List.of(march), null, cashMethod, cashBox, today)).statusCode())
                .isEqualTo(201);

        Map<String, Object> after = chargeRow(march);
        assertThat(new BigDecimal(after.get("amount").toString())).isEqualByComparingTo("8500.00");
        assertThat(after.get("description")).isEqualTo(before.get("description"));
        assertThat(after.get("billing_period_id")).isEqualTo(before.get("billing_period_id"));
        assertThat(after.get("concept_id")).isEqualTo(before.get("concept_id"));
        assertThat(count("charges")).isEqualTo(charges);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM charges WHERE status = 'CANCELLED'", Integer.class)).isZero();
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede cobrar, el administrador sí")
    void soloSecretariaYAdministrador() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        String body = request(member, List.of(march), null, cashMethod, cashBox, today);

        Errors.verify(loggedIn("contador@gmail.com").post(URL, body), 403, "FORBIDDEN");
        assertThat(count("payments")).isZero();
        assertThat(loggedIn("admin@gmail.com").post(URL, body).statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("Datos inválidos: sin medio, un cargo de otro socio o un pagador inexistente responden VALIDATION_ERROR")
    void datosInvalidos() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long other = createMember("Luis", "Medina", LocalDate.of(1988, 5, 1), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");
        long othersCharge = charge(other, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");

        HttpResponse<String> noMethod = staff.post(URL, "{\"memberId\": " + member + ", \"chargeIds\": [" + march
                + "], \"payerPersonId\": null, \"financialAccountId\": " + cashBox + ", \"paidOn\": \"" + today + "\"}");
        HttpResponse<String> foreign = staff.post(URL, request(member, List.of(march, othersCharge), null, cashMethod,
                cashBox, today));
        HttpResponse<String> ghostPayer = staff.post(URL, request(member, List.of(march), 99999L, cashMethod, cashBox,
                today));

        Errors.verify(noMethod, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(noMethod.body(), "$.details.fields")).contains("paymentMethodId");
        Errors.verify(foreign, 400, "VALIDATION_ERROR");
        Errors.verify(ghostPayer, 400, "VALIDATION_ERROR");
        assertThat(count("payments")).isZero();
    }

    @Test
    @DisplayName("Socio inexistente: responde MEMBER_NOT_FOUND")
    void socioInexistente() {
        Errors.verify(staff.post(URL, request(9999, List.of(1L), null, cashMethod, cashBox, today)),
                404, "MEMBER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED y no se registra nada")
    void sinSesion() {
        long member = createMember("Juana", "Peralta", LocalDate.of(1990, 3, 14), null);
        long march = charge(member, YearMonth.of(2026, 3), "Cuota societaria - Marzo 2026", "8500.00");

        Errors.verify(new Client(port).post(URL, request(member, List.of(march), null, cashMethod, cashBox, today)),
                401, "UNAUTHENTICATED");
        assertThat(count("payments")).isZero();
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String pendingUrl(long memberId) {
        return "/api/members/" + memberId + "/charges/pending";
    }

    private static String request(long memberId, List<Long> chargeIds, Long payerPersonId, long methodId,
                                  long accountId, LocalDate paidOn) {
        String ids = chargeIds.stream().map(String::valueOf).collect(Collectors.joining(", ", "[", "]"));
        return "{\"memberId\": " + memberId + ", \"chargeIds\": " + ids + ", \"payerPersonId\": " + payerPersonId
                + ", \"paymentMethodId\": " + methodId + ", \"financialAccountId\": " + accountId
                + ", \"paidOn\": \"" + paidOn + "\"}";
    }

    private String paidOn(HttpResponse<String> response) {
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        return jdbc.queryForObject("SELECT paid_on FROM payments WHERE id = ?", Date.class, id).toString();
    }

    private Map<String, Object> byId(List<Map<String, Object>> list, long id) {
        List<Map<String, Object>> found = list.stream().filter(e -> ((Number) e.get("id")).longValue() == id).toList();
        assertThat(found).as("el elemento %d en la respuesta", id).hasSize(1);
        return found.get(0);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private long deskCounter() {
        return jdbc.queryForObject("SELECT last_desk_receipt_number FROM club_settings", Long.class);
    }

    private Map<String, Object> chargeRow(long id) {
        return jdbc.queryForMap("SELECT c.*, c.status::text AS status FROM charges c WHERE id = ?", id);
    }

    private long userId(String email) {
        return jdbc.queryForObject("SELECT id FROM users WHERE lower(email) = ?", Long.class, email);
    }

    private long personOf(long memberId) {
        return jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
    }

    private long createAccount(String numberCode, String name, String type) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, ?::account_type, true, true) RETURNING id", Long.class, numberCode, name, type);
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

    private long createPerson(String firstName, String lastName, String email) {
        return jdbc.queryForObject("INSERT INTO people (first_name, last_name, birth_date, email) "
                + "VALUES (?, ?, DATE '1975-01-01', ?) RETURNING id", Long.class, firstName, lastName, email);
    }

    private long createMember(String firstName, String lastName, LocalDate birthDate, String email) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, birth_date, email) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, firstName, lastName, Date.valueOf(birthDate), email);
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id",
                Long.class, person, nextMemberNumber++, category);
    }

    private void guardian(long memberId, long personId, boolean primary) {
        jdbc.update("INSERT INTO member_guardians (member_id, guardian_person_id, relationship, is_primary) "
                + "VALUES (?, ?, 'Padre', ?)", memberId, personId, primary);
    }

    private long period(YearMonth month) {
        jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) ON CONFLICT (year, month) "
                + "DO NOTHING", month.getYear(), month.getMonthValue(), Date.valueOf(month.atDay(10)));
        return jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class,
                month.getYear(), month.getMonthValue());
    }

    /** Un cargo pendiente, reclamado al propio socio. */
    private long charge(long memberId, YearMonth month, String description, String amount) {
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'OTHER', ?, ?, ?, ?, 'PENDING') RETURNING id", Long.class, period(month), memberId,
                personOf(memberId), concept, description, new BigDecimal(amount), incomeAccount);
    }

    /** Pone el cargo en un lote de débito del período, con el estado del lote y el resultado del ítem. */
    private void debit(long memberId, YearMonth month, long chargeId, String batchStatus, String result) {
        long mandate = jdbc.queryForObject("INSERT INTO debit_mandates (payer_person_id, payment_method_id, cbu, "
                + "authorized_on) VALUES (?, ?, '0110000000000000000001', DATE '2025-01-01') RETURNING id", Long.class,
                personOf(memberId), transferMethod);
        long batch = jdbc.queryForObject("INSERT INTO debit_batches (billing_period_id, status, presented_on, "
                + "processed_on) VALUES (?, ?::debit_batch_status, ?, ?) RETURNING id", Long.class, period(month),
                batchStatus, "DRAFT".equals(batchStatus) ? null : Date.valueOf(month.atDay(5)),
                "PROCESSED".equals(batchStatus) ? Date.valueOf(month.atDay(20)) : null);
        long item = jdbc.queryForObject("INSERT INTO debit_batch_items (debit_batch_id, debit_mandate_id, reference, "
                + "amount, result, rejection_reason) VALUES (?, ?, ?, 8500, ?::debit_item_result, ?) RETURNING id",
                Long.class, batch, mandate, "REF-" + chargeId, result,
                "REJECTED".equals(result) ? "Fondos insuficientes" : null);
        jdbc.update("INSERT INTO debit_batch_item_charges (debit_batch_item_id, charge_id) VALUES (?, ?)", item, chargeId);
    }
}
