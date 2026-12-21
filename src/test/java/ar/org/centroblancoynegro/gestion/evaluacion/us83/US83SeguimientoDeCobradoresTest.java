package ar.org.centroblancoynegro.gestion.evaluacion.us83;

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
 * Tests ocultos de la US-83 · Seguir la cartera y los resultados de los cobradores.
 *
 * Son de caja negra: los cobradores, las carteras y las visitas se cargan con
 * SQL directo (el ABM de cobradores, armar la cartera y registrar visitas son
 * otras historias), y se consulta solo por HTTP. Casi todo usa julio de 2026;
 * el período por defecto usa el mes en curso del club.
 * Ir a la ficha del socio, al recibo o a armar la cartera, y el mensaje de
 * «sin resultados», son de la pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-83 · Seguir la cartera y los resultados de los cobradores")
class US83SeguimientoDeCobradoresTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/collection-follow-up";

    private static final String VISITS = URL + "/visits";

    private static final YearMonth JULY = YearMonth.of(2026, 7);

    private static final YearMonth JUNE = YearMonth.of(2026, 6);

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    long fees;

    long box;

    long cash;

    long category;

    long concept;

    int nextReceipt;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cobradores, carteras, cargos, pagos, movimientos).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "billing_periods, payment_methods, financial_accounts RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        nextReceipt = 1;

        fees = account("4.1.1.01.001", "Cuotas sociales", "INCOME");
        box = financialAccount("CAJA", "Caja sede", "CASH");
        cash = jdbc.queryForObject("INSERT INTO payment_methods (code, name, financial_account_type) "
                + "VALUES ('CASH', 'Efectivo', 'CASH') RETURNING id", Long.class);
        category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, fees);
        concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VAR', 'Varios', ?) RETURNING id", Long.class, fees);
    }

    // ------------------------------------------------------------------
    //  Qué se ve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Por cobrador y período: las visitas de ese cobrador en ese mes, no las de otro cobrador ni otro mes")
    void porCobradorYPeriodo() {
        long benitez = collector("Ana", "Benítez");
        long ibanez = collector("Bruno", "Ibáñez");
        visit(benitez, member(1001, "Juana", "Acosta", null), JULY, "PENDING", null, null);
        visit(benitez, member(1002, "Pedro", "Gómez", null), JULY, "NOT_HOME", LocalDate.of(2026, 7, 5), null);
        visit(benitez, member(1003, "Rosa", "Luna", null), JUNE, "NOT_HOME", LocalDate.of(2026, 6, 5), null);
        visit(ibanez, member(1004, "Oscar", "Medina", null), JULY, "PENDING", null, null);

        String body = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez).body();

        assertThat((String) JsonPath.read(body, "$.month")).isEqualTo("2026-07");
        assertThat(memberNumbers(body)).containsExactlyInAnyOrder(1001, 1002);
        assertThat(JsonPath.<List<Integer>>read(body, "$.items[*].collector.id")).containsOnly((int) benitez);
    }

    @Test
    @DisplayName("Detalle de cada visita: socio con número y teléfono, deuda, resultado, fecha de visita y nota")
    void detalleDeCadaVisita() {
        long benitez = collector("Ana", "Benítez");
        long juana = member(1090, "Juana", "Peralta", "2926 401234");
        charge(juana, JULY, "8500", "PENDING");
        long visit = visit(benitez, juana, JULY, "NOT_HOME", LocalDate.of(2026, 7, 8), "Volver el sábado");

        String body = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez).body();

        assertThat(((Number) JsonPath.read(body, "$.items[0].id")).longValue()).isEqualTo(visit);
        assertThat(((Number) JsonPath.read(body, "$.items[0].member.id")).longValue()).isEqualTo(juana);
        assertThat((Integer) JsonPath.read(body, "$.items[0].member.memberNumber")).isEqualTo(1090);
        assertThat((String) JsonPath.read(body, "$.items[0].member.name")).contains("Peralta").contains("Juana");
        assertThat((String) JsonPath.read(body, "$.items[0].member.phone")).isEqualTo("2926 401234");
        assertThat(amount(body, "$.items[0].debt")).isEqualByComparingTo("8500");
        assertThat((String) JsonPath.read(body, "$.items[0].result")).isEqualTo("NOT_HOME");
        assertThat((String) JsonPath.read(body, "$.items[0].visitedOn")).isEqualTo("2026-07-08");
        assertThat((String) JsonPath.read(body, "$.items[0].notes")).isEqualTo("Volver el sábado");
        assertThat((Object) JsonPath.read(body, "$.items[0].payment")).isNull();
        assertThat((String) JsonPath.read(body, "$.items[0].collector.name")).contains("Benítez");
    }

    @Test
    @DisplayName("Deuda actual: suma de los cargos pendientes del socio hoy, de cualquier período; no cuenta pagados ni anulados")
    void deudaActual() {
        long benitez = collector("Ana", "Benítez");
        long juana = member(1090, "Juana", "Peralta", null);
        long other = member(1091, "Pedro", "Peralta", null);
        charge(juana, YearMonth.of(2026, 5), "3000", "PENDING");
        charge(juana, JULY, "5000", "PENDING");
        charge(juana, YearMonth.of(2026, 9), "2500", "PENDING");
        charge(juana, JUNE, "9000", "PAID");
        charge(juana, JUNE, "4000", "CANCELLED");
        charge(other, JULY, "7000", "PENDING");
        visit(benitez, juana, JULY, "WILL_PAY_LATER", LocalDate.of(2026, 7, 8), null);

        String body = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez).body();

        assertThat(amount(body, "$.items[0].debt")).isEqualByComparingTo("10500");
    }

    @Test
    @DisplayName("Visitas cobradas: traen el pago con su número de recibo y su importe")
    void visitasCobradas() {
        long benitez = collector("Ana", "Benítez");
        long juana = member(1090, "Juana", "Peralta", null);
        long payment = pay(juana, LocalDate.of(2026, 7, 8), account(benitez), "8500", "3500");
        visit(benitez, juana, JULY, "COLLECTED", LocalDate.of(2026, 7, 8), payment);

        String body = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez).body();

        assertThat((String) JsonPath.read(body, "$.items[0].result")).isEqualTo("COLLECTED");
        assertThat(((Number) JsonPath.read(body, "$.items[0].payment.id")).longValue()).isEqualTo(payment);
        assertThat((String) JsonPath.read(body, "$.items[0].payment.receiptNumber")).isEqualTo("C-000001");
        assertThat(amount(body, "$.items[0].payment.amount")).isEqualByComparingTo("12000");
    }

    @Test
    @DisplayName("Pendiente con nota: una visita pendiente con nota figura como pendiente y muestra la nota")
    void pendienteConNota() {
        long benitez = collector("Ana", "Benítez");
        visit(benitez, member(1090, "Juana", "Peralta", null), JULY, "PENDING", null, "Se anuló el cobro, volver a pasar");

        String body = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez).body();

        assertThat((String) JsonPath.read(body, "$.items[0].result")).isEqualTo("PENDING");
        assertThat((String) JsonPath.read(body, "$.items[0].notes")).isEqualTo("Se anuló el cobro, volver a pasar");
        assertThat((Object) JsonPath.read(body, "$.items[0].visitedOn")).isNull();
        assertThat((Object) JsonPath.read(body, "$.items[0].payment")).isNull();
    }

    @Test
    @DisplayName("Visitas sin registrar: un socio asignado que no se visitó figura como pendiente, sin fecha ni nota")
    void visitasSinRegistrar() {
        long benitez = collector("Ana", "Benítez");
        visit(benitez, member(1090, "Juana", "Peralta", null), JULY, "PENDING", null, null);

        String body = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez).body();

        assertThat((String) JsonPath.read(body, "$.items[0].result")).isEqualTo("PENDING");
        assertThat((Object) JsonPath.read(body, "$.items[0].visitedOn")).isNull();
        assertThat((Object) JsonPath.read(body, "$.items[0].notes")).isNull();
        assertThat(JsonPath.<Integer>read(staff.get(URL + "?month=2026-07").body(), "$.collectors[0].pending")).isEqualTo(1);
    }

    @Test
    @DisplayName("Resumen: socios asignados, cobrados y cuánto suman, y cuántos en cada uno de los otros resultados")
    void resumen() {
        long benitez = collector("Ana", "Benítez");
        julyPortfolio(benitez);
        visit(benitez, member(1201, "Otro", "Mes", null), JUNE, "NOT_HOME", LocalDate.of(2026, 6, 4), null);

        String body = staff.get(URL + "?month=2026-07").body();

        assertThat(((Number) JsonPath.read(body, "$.collectors[0].collector.id")).longValue()).isEqualTo(benitez);
        Map<String, Object> summary = JsonPath.read(body, "$.collectors[0]");
        assertThat(summary).containsEntry("assigned", 9).containsEntry("pending", 2).containsEntry("collected", 2)
                .containsEntry("alreadyPaid", 1).containsEntry("willPayLater", 1).containsEntry("notHome", 1)
                .containsEntry("refused", 1).containsEntry("moved", 1);
        assertThat(amount(body, "$.collectors[0].collectedAmount")).isEqualByComparingTo("20000");
    }

    @Test
    @DisplayName("Sin rendir: es el saldo de hoy de la cuenta del cobrador, igual al del listado, sea cual sea el mes")
    void sinRendir() {
        long benitez = collector("Ana", "Benítez");
        julyPortfolio(benitez);
        long june = member(1201, "Otro", "Mes", null);
        visit(benitez, june, JUNE, "COLLECTED", LocalDate.of(2026, 6, 4), pay(june, LocalDate.of(2026, 6, 4),
                account(benitez), "5000"));
        transfer(LocalDate.of(2026, 7, 20), account(benitez), box, "Rendición de julio", "15000");

        String july = staff.get(URL + "?month=2026-07").body();
        String juneBody = staff.get(URL + "?month=2026-06").body();
        String list = staff.get("/api/financial-accounts").body();

        BigDecimal balance = amount(list, "$[?(@.id == " + account(benitez) + ")].balance");
        assertThat(amount(july, "$.collectors[0].unrendered")).isEqualByComparingTo(balance).isEqualByComparingTo("10000");
        assertThat(amount(juneBody, "$.collectors[0].unrendered")).isEqualByComparingTo("10000");
        assertThat(amount(july, "$.collectors[0].collectedAmount")).as("lo cobrado no es lo sin rendir")
                .isEqualByComparingTo("20000");
    }

    @Test
    @DisplayName("Todos los cobradores: los que tuvieron cartera ese mes, activos o no, ordenados por nombre")
    void todosLosCobradores() {
        long quiroga = collector("Carlos", "Quiroga");
        long benitez = collector("Ana", "Benítez");
        long ibanez = collector("Bruno", "Ibáñez");
        long sosa = collector("Diego", "Sosa");
        jdbc.update("UPDATE collectors SET is_active = false WHERE id = ?", ibanez);
        visit(quiroga, member(1001, "Juana", "Acosta", null), JULY, "PENDING", null, null);
        visit(benitez, member(1002, "Pedro", "Gómez", null), JULY, "NOT_HOME", LocalDate.of(2026, 7, 5), null);
        visit(benitez, member(1003, "Rosa", "Luna", null), JULY, "PENDING", null, null);
        visit(ibanez, member(1004, "Oscar", "Medina", null), JULY, "MOVED", LocalDate.of(2026, 7, 6), null);
        visit(sosa, member(1005, "Silvia", "Romero", null), JUNE, "PENDING", null, null);

        String body = staff.get(URL + "?month=2026-07").body();

        assertThat(JsonPath.<List<Integer>>read(body, "$.collectors[*].collector.id"))
                .containsExactly((int) benitez, (int) ibanez, (int) quiroga);
        assertThat(JsonPath.<List<Integer>>read(body, "$.collectors[*].assigned")).containsExactly(2, 1, 1);
        assertThat(JsonPath.<Boolean>read(body, "$.collectors[1].collector.isActive")).isFalse();
        assertThat(JsonPath.<Boolean>read(body, "$.collectors[0].collector.isActive")).isTrue();
        assertThat((String) JsonPath.read(body, "$.collectors[1].collector.name")).contains("Ibáñez");
    }

    @Test
    @DisplayName("Orden: primero las pendientes y después las demás, cada grupo por apellido y nombre")
    void orden() {
        long benitez = collector("Ana", "Benítez");
        visit(benitez, member(1001, "Juana", "Romero", null), JULY, "NOT_HOME", LocalDate.of(2026, 7, 5), null);
        visit(benitez, member(1002, "Pedro", "Alvarez", null), JULY, "PENDING", null, null);
        visit(benitez, member(1003, "Rosa", "Acosta", null), JULY, "REFUSED", LocalDate.of(2026, 7, 6), null);
        visit(benitez, member(1004, "Oscar", "Sanchez", null), JULY, "PENDING", null, null);
        visit(benitez, member(1005, "Silvia", "Medina", null), JULY, "ALREADY_PAID", LocalDate.of(2026, 7, 7), null);
        visit(benitez, member(1006, "Ana", "Medina", null), JULY, "WILL_PAY_LATER", LocalDate.of(2026, 7, 7), null);
        visit(benitez, member(1007, "Ana", "Alvarez", null), JULY, "PENDING", null, null);

        String body = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez).body();

        assertThat(memberNumbers(body)).containsExactly(1007, 1002, 1004, 1003, 1006, 1005, 1001);
    }

    // ------------------------------------------------------------------
    //  Buscar y filtrar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Filtrar por resultado: con uno o varios resultados vienen solo esas visitas")
    void filtrarPorResultado() {
        long benitez = collector("Ana", "Benítez");
        julyPortfolio(benitez);

        String one = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez + "&results=REFUSED").body();
        String two = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez + "&results=COLLECTED,MOVED").body();

        assertThat(JsonPath.<List<String>>read(one, "$.items[*].result")).containsExactly("REFUSED");
        assertThat(JsonPath.<List<String>>read(two, "$.items[*].result")).containsExactlyInAnyOrder("COLLECTED",
                "COLLECTED", "MOVED");
    }

    @Test
    @DisplayName("A quién volver: van a pagar después y no estaban, con su teléfono")
    void aQuienVolver() {
        long benitez = collector("Ana", "Benítez");
        julyPortfolio(benitez);

        String body = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez + "&results=WILL_PAY_LATER,NOT_HOME")
                .body();

        assertThat(memberNumbers(body)).containsExactlyInAnyOrder(1104, 1105);
        assertThat(JsonPath.<List<String>>read(body, "$.items[*].member.phone"))
                .containsExactlyInAnyOrder("2926 400104", "2926 400105");
    }

    @Test
    @DisplayName("Buscar por socio: por nombre o número, del mes elegido y de cualquier cobrador")
    void buscarPorSocio() {
        long benitez = collector("Ana", "Benítez");
        long ibanez = collector("Bruno", "Ibáñez");
        long juana = member(1090, "Juana", "Peralta", null);
        visit(benitez, juana, JULY, "NOT_HOME", LocalDate.of(2026, 7, 5), null);
        visit(ibanez, member(1091, "Pedro", "Peralta", null), JULY, "PENDING", null, null);
        visit(ibanez, juana, JUNE, "REFUSED", LocalDate.of(2026, 6, 5), null);
        visit(benitez, member(1092, "Rosa", "Luna", null), JULY, "PENDING", null, null);

        String byName = staff.get(VISITS + "?month=2026-07&search=peralta").body();
        String byNumber = staff.get(VISITS + "?month=2026-07&search=1090").body();

        assertThat(memberNumbers(byName)).containsExactlyInAnyOrder(1090, 1091);
        assertThat(JsonPath.<List<Integer>>read(byName, "$.items[*].collector.id"))
                .containsExactlyInAnyOrder((int) benitez, (int) ibanez);
        assertThat(memberNumbers(byNumber)).containsExactly(1090);
        assertThat(JsonPath.<List<String>>read(byNumber, "$.items[*].result")).containsExactly("NOT_HOME");
    }

    @Test
    @DisplayName("Períodos anteriores: un mes pasado trae los resultados registrados; la deuda y lo sin rendir son de hoy")
    void periodosAnteriores() {
        long benitez = collector("Ana", "Benítez");
        long juana = member(1090, "Juana", "Peralta", null);
        visit(benitez, juana, JUNE, "WILL_PAY_LATER", LocalDate.of(2026, 6, 12), "Paga a fin de mes");
        charge(juana, JUNE, "8500", "PAID");
        charge(juana, JULY, "9000", "PENDING");
        long rosa = member(1091, "Rosa", "Luna", null);
        visit(benitez, rosa, JULY, "COLLECTED", LocalDate.of(2026, 7, 3), pay(rosa, LocalDate.of(2026, 7, 3),
                account(benitez), "4000"));

        String visits = staff.get(VISITS + "?month=2026-06&collectorId=" + benitez).body();
        String summary = staff.get(URL + "?month=2026-06").body();

        assertThat(memberNumbers(visits)).containsExactly(1090);
        assertThat((String) JsonPath.read(visits, "$.items[0].result")).isEqualTo("WILL_PAY_LATER");
        assertThat((String) JsonPath.read(visits, "$.items[0].visitedOn")).isEqualTo("2026-06-12");
        assertThat((String) JsonPath.read(visits, "$.items[0].notes")).isEqualTo("Paga a fin de mes");
        assertThat(amount(visits, "$.items[0].debt")).as("la de hoy, no la de junio").isEqualByComparingTo("9000");
        assertThat(amount(summary, "$.collectors[0].unrendered")).as("el saldo de hoy").isEqualByComparingTo("4000");
    }

    @Test
    @DisplayName("Período por defecto: sin month es el mes en curso")
    void periodoPorDefecto() {
        long benitez = collector("Ana", "Benítez");
        YearMonth current = YearMonth.from(today);
        visit(benitez, member(1001, "Juana", "Acosta", null), current, "PENDING", null, null);
        visit(benitez, member(1002, "Pedro", "Gómez", null), current.minusMonths(1), "PENDING", null, null);

        String visits = staff.get(VISITS + "?collectorId=" + benitez).body();
        String summary = staff.get(URL).body();

        assertThat((String) JsonPath.read(visits, "$.month")).isEqualTo(current.toString());
        assertThat(memberNumbers(visits)).containsExactly(1001);
        assertThat((String) JsonPath.read(summary, "$.month")).isEqualTo(current.toString());
        assertThat(JsonPath.<Integer>read(summary, "$.collectors[0].assigned")).isEqualTo(1);
    }

    @Test
    @DisplayName("Sin resultados: un mes sin cartera o un filtro sin coincidencias responde 200 con listas vacías")
    void sinResultados() {
        long benitez = collector("Ana", "Benítez");
        visit(benitez, member(1001, "Juana", "Acosta", null), JULY, "PENDING", null, null);

        HttpResponse<String> emptyMonth = staff.get(URL + "?month=2026-01");
        HttpResponse<String> emptyVisits = staff.get(VISITS + "?month=2026-01&collectorId=" + benitez);
        HttpResponse<String> noMatch = staff.get(VISITS + "?month=2026-07&search=zzzz");
        HttpResponse<String> noResult = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez + "&results=MOVED");

        assertThat(emptyMonth.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<List<Object>>read(emptyMonth.body(), "$.collectors")).isEmpty();
        for (HttpResponse<String> response : List.of(emptyVisits, noMatch, noResult)) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(JsonPath.<List<Object>>read(response.body(), "$.items")).isEmpty();
        }
    }

    // ------------------------------------------------------------------
    //  Casos que se ven distinto
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sin deuda: un socio pendiente que ya pagó todo figura como pendiente con deuda cero")
    void sinDeuda() {
        long benitez = collector("Ana", "Benítez");
        long juana = member(1090, "Juana", "Peralta", null);
        pay(juana, LocalDate.of(2026, 7, 4), box, "8500");
        visit(benitez, juana, JULY, "PENDING", null, null);

        String body = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez).body();

        assertThat((String) JsonPath.read(body, "$.items[0].result")).isEqualTo("PENDING");
        assertThat(amount(body, "$.items[0].debt")).isEqualByComparingTo("0");
        assertThat((Object) JsonPath.read(body, "$.items[0].payment")).as("el pago de mostrador no es de la visita").isNull();
    }

    @Test
    @DisplayName("Ya había pagado: se distingue de una cobrada porque no tiene recibo")
    void yaHabiaPagado() {
        long benitez = collector("Ana", "Benítez");
        long juana = member(1090, "Juana", "Peralta", null);
        long rosa = member(1091, "Rosa", "Luna", null);
        visit(benitez, juana, JULY, "ALREADY_PAID", LocalDate.of(2026, 7, 5), null);
        visit(benitez, rosa, JULY, "COLLECTED", LocalDate.of(2026, 7, 5), pay(rosa, LocalDate.of(2026, 7, 5),
                account(benitez), "8500"));

        String body = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez).body();

        assertThat(JsonPath.<List<String>>read(body, "$.items[?(@.member.memberNumber == 1090)].result"))
                .containsExactly("ALREADY_PAID");
        assertThat(JsonPath.<List<Object>>read(body, "$.items[?(@.member.memberNumber == 1090)].payment")).containsOnlyNulls();
        assertThat(JsonPath.<List<String>>read(body, "$.items[?(@.member.memberNumber == 1091)].payment.receiptNumber"))
                .containsExactly("C-000001");
    }

    @Test
    @DisplayName("Cobro anulado: la visita vuelve a pendiente con su nota, y el pago anulado no suma ni en cobrado ni en sin rendir")
    void cobroAnulado() {
        long benitez = collector("Ana", "Benítez");
        long juana = member(1090, "Juana", "Peralta", null);
        long payment = pay(juana, LocalDate.of(2026, 7, 5), account(benitez), "8500");
        jdbc.update("UPDATE charges SET status = 'PENDING', payment_id = NULL WHERE payment_id = ?", payment);
        jdbc.update("UPDATE payments SET status = 'CANCELLED', cancelled_on = paid_on, cancelled_reason = 'Error' "
                + "WHERE id = ?", payment);
        visit(benitez, juana, JULY, "PENDING", null, "Se anuló el cobro, volver a pasar");

        String visits = staff.get(VISITS + "?month=2026-07&collectorId=" + benitez).body();
        String summary = staff.get(URL + "?month=2026-07").body();

        assertThat((String) JsonPath.read(visits, "$.items[0].result")).isEqualTo("PENDING");
        assertThat((String) JsonPath.read(visits, "$.items[0].notes")).isEqualTo("Se anuló el cobro, volver a pasar");
        assertThat(amount(visits, "$.items[0].debt")).isEqualByComparingTo("8500");
        assertThat(JsonPath.<Integer>read(summary, "$.collectors[0].collected")).isZero();
        assertThat(amount(summary, "$.collectors[0].collectedAmount")).isEqualByComparingTo("0");
        assertThat(amount(summary, "$.collectors[0].unrendered")).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------
    //  No escribe nada, permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Consultar no modifica: después de consultar y filtrar, visitas, pagos y cargos quedan iguales")
    void consultarNoModifica() {
        long benitez = collector("Ana", "Benítez");
        julyPortfolio(benitez);
        String snapshot = "SELECT 'v' || id AS k, result::text || coalesce(visited_on::text, '') AS s, "
                + "coalesce(payment_id::text, '') || coalesce(visit_notes, '') AS a FROM collection_assignments "
                + "UNION ALL SELECT 'c' || id, status::text, amount::text || coalesce(payment_id::text, '') FROM charges "
                + "UNION ALL SELECT 'p' || id, status::text, total_amount::text FROM payments "
                + "UNION ALL SELECT 'k' || id, is_active::text, financial_account_id::text FROM collectors ORDER BY 1";
        List<Map<String, Object>> before = jdbc.queryForList(snapshot);

        staff.get(URL + "?month=2026-07");
        staff.get(URL);
        staff.get(VISITS + "?month=2026-07&collectorId=" + benitez + "&results=PENDING,NOT_HOME");
        staff.get(VISITS + "?month=2026-07&search=1101");

        assertThat(jdbc.queryForList(snapshot)).isEqualTo(before);
    }

    @Test
    @DisplayName("Secretaría y administrador: los dos ven el seguimiento; contador, portero y cobrador reciben FORBIDDEN")
    void permisos() {
        long benitez = collector("Ana", "Benítez");
        visit(benitez, member(1001, "Juana", "Acosta", null), JULY, "PENDING", null, null);
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("portero@gmail.com", PASSWORD_HASH, true, "GATEKEEPER");
        data.createUser("cobrador@gmail.com", PASSWORD_HASH, true, "COLLECTOR");

        for (String url : List.of(URL + "?month=2026-07", VISITS + "?month=2026-07&collectorId=" + benitez)) {
            assertThat(staff.get(url).statusCode()).as(url).isEqualTo(200);
            assertThat(loggedIn("admin@gmail.com").get(url).statusCode()).as(url).isEqualTo(200);
            Errors.verify(loggedIn("contador@gmail.com").get(url), 403, "FORBIDDEN");
            Errors.verify(loggedIn("portero@gmail.com").get(url), 403, "FORBIDDEN");
            Errors.verify(loggedIn("cobrador@gmail.com").get(url), 403, "FORBIDDEN");
        }
    }

    @Test
    @DisplayName("Mes inválido: un month que no es AAAA-MM responde VALIDATION_ERROR en month")
    void mesInvalido() {
        for (String url : List.of(URL + "?month=2026-13", VISITS + "?month=julio")) {
            HttpResponse<String> response = staff.get(url);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat(JsonPath.<List<String>>read(response.body(), "$.details.fields")).as(url).contains("month");
        }
    }

    @Test
    @DisplayName("Resultado inexistente: un valor de results que no existe responde VALIDATION_ERROR en results")
    void resultadoInexistente() {
        HttpResponse<String> response = staff.get(VISITS + "?month=2026-07&results=NOT_HOME,LOST");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(JsonPath.<List<String>>read(response.body(), "$.details.fields")).contains("results");
    }

    @Test
    @DisplayName("Cobrador inexistente: responde 404 COLLECTOR_NOT_FOUND")
    void cobradorInexistente() {
        Errors.verify(staff.get(VISITS + "?month=2026-07&collectorId=999999"), 404, "COLLECTOR_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED en los dos endpoints")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL + "?month=2026-07"), 401, "UNAUTHENTICATED");
        Errors.verify(new Client(port).get(VISITS + "?month=2026-07"), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    /**
     * La cartera de julio: 9 socios. Cobrados 1101 ($8.000) y 1102 ($12.000), ya había pagado 1103,
     * va a pagar después 1104, no estaba 1105, no quiso pagar 1106, se mudó 1107 y pendientes 1108 y 1109.
     */
    private void julyPortfolio(long collectorId) {
        long financial = account(collectorId);
        long a = member(1101, "Socio", "Cobrado Uno", "2926 400101");
        visit(collectorId, a, JULY, "COLLECTED", LocalDate.of(2026, 7, 3), pay(a, LocalDate.of(2026, 7, 3), financial, "8000"));
        long b = member(1102, "Socio", "Cobrado Dos", "2926 400102");
        visit(collectorId, b, JULY, "COLLECTED", LocalDate.of(2026, 7, 4), pay(b, LocalDate.of(2026, 7, 4), financial,
                "5000", "7000"));
        visit(collectorId, member(1103, "Socio", "Ya Pago", "2926 400103"), JULY, "ALREADY_PAID",
                LocalDate.of(2026, 7, 5), null);
        visit(collectorId, member(1104, "Socio", "Paga Despues", "2926 400104"), JULY, "WILL_PAY_LATER",
                LocalDate.of(2026, 7, 5), null);
        visit(collectorId, member(1105, "Socio", "No Estaba", "2926 400105"), JULY, "NOT_HOME",
                LocalDate.of(2026, 7, 6), null);
        visit(collectorId, member(1106, "Socio", "No Quiso", "2926 400106"), JULY, "REFUSED", LocalDate.of(2026, 7, 6),
                null);
        visit(collectorId, member(1107, "Socio", "Se Mudo", "2926 400107"), JULY, "MOVED", LocalDate.of(2026, 7, 7), null);
        visit(collectorId, member(1108, "Socio", "Pendiente Uno", "2926 400108"), JULY, "PENDING", null, null);
        visit(collectorId, member(1109, "Socio", "Pendiente Dos", "2926 400109"), JULY, "PENDING", null, null);
    }

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private static List<Integer> memberNumbers(String body) {
        return JsonPath.read(body, "$.items[*].member.memberNumber");
    }

    private static BigDecimal amount(String body, String path) {
        Object value = JsonPath.read(body, path);
        if (value instanceof List<?> list) {
            assertThat(list).as(path).hasSize(1);
            value = list.get(0);
        }
        return new BigDecimal(value.toString());
    }

    private long account(String numberCode, String name, String type) {
        return jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                + "VALUES (?, ?, ?::account_type, true, true) RETURNING id", Long.class, numberCode, name, type);
    }

    private long financialAccount(String code, String name, String type) {
        long accountId = account("1.1." + code, "Activo " + code, "ASSET");
        return jdbc.queryForObject("INSERT INTO financial_accounts (code, name, account_type, account_id) "
                + "VALUES (?, ?, ?::financial_account_type, ?) RETURNING id", Long.class, code, name, type, accountId);
    }

    /** Un cobrador activo con su propia cuenta a rendir. */
    private long collector(String firstName, String lastName) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name) VALUES (?, ?) RETURNING id",
                Long.class, firstName, lastName);
        long financial = financialAccount("COB" + person, "A rendir " + lastName, "CASH");
        return jdbc.queryForObject("INSERT INTO collectors (person_id, financial_account_id) VALUES (?, ?) RETURNING id",
                Long.class, person, financial);
    }

    /** La cuenta a rendir del cobrador. */
    private long account(long collectorId) {
        return jdbc.queryForObject("SELECT financial_account_id FROM collectors WHERE id = ?", Long.class, collectorId);
    }

    private long member(int number, String firstName, String lastName, String phone) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, phone) VALUES (?, ?, ?) "
                + "RETURNING id", Long.class, firstName, lastName, phone);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id", Long.class, person, number, category);
    }

    private long period(YearMonth month) {
        jdbc.update("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) ON CONFLICT (year, month) "
                + "DO NOTHING", month.getYear(), month.getMonthValue(), Date.valueOf(month.atDay(10)));
        return jdbc.queryForObject("SELECT id FROM billing_periods WHERE year = ? AND month = ?", Long.class,
                month.getYear(), month.getMonthValue());
    }

    private long charge(long memberId, YearMonth month, String amount, String status) {
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "concept_id, description, amount, income_account_id, status) "
                + "VALUES (?, ?, ?, 'OTHER', ?, ?, ?, ?, ?::charge_status) RETURNING id", Long.class,
                period(month), memberId, person, concept, "Cuota social - " + month, new BigDecimal(amount), fees, status);
    }

    /** Un pago vigente del socio en esa cuenta financiera, con un cargo de julio pagado por cada importe. Recibos C-000001… */
    private long pay(long memberId, LocalDate paidOn, long financialAccountId, String... amounts) {
        BigDecimal total = BigDecimal.ZERO;
        for (String amount : amounts) {
            total = total.add(new BigDecimal(amount));
        }
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
        long payment = jdbc.queryForObject("INSERT INTO payments (receipt_number, payer_person_id, payment_method_id, "
                + "financial_account_id, paid_on, total_amount) VALUES (?, ?, ?, ?, ?, ?) RETURNING id", Long.class,
                String.format("C-%06d", nextReceipt++), person, cash, financialAccountId, Date.valueOf(paidOn), total);
        for (String amount : amounts) {
            long charge = charge(memberId, YearMonth.from(paidOn), amount, "PAID");
            jdbc.update("UPDATE charges SET payment_id = ? WHERE id = ?", payment, charge);
        }
        return payment;
    }

    private long visit(long collectorId, long memberId, YearMonth month, String result, LocalDate visitedOn, Object notesOrPayment) {
        String notes = notesOrPayment instanceof String text ? text : null;
        Long payment = notesOrPayment instanceof Long id ? id : null;
        return jdbc.queryForObject("INSERT INTO collection_assignments (collector_id, member_id, billing_period_id, result, "
                + "visit_notes, visited_on, payment_id) VALUES (?, ?, ?, ?::visit_result, ?, ?, ?) RETURNING id",
                Long.class, collectorId, memberId, period(month), result, notes,
                visitedOn == null ? null : Date.valueOf(visitedOn), payment);
    }

    private void transfer(LocalDate date, long from, long to, String description, String amount) {
        jdbc.update("INSERT INTO account_transfers (from_financial_account_id, to_financial_account_id, transfer_date, "
                + "amount, description) VALUES (?, ?, ?, ?, ?)", from, to, Date.valueOf(date), new BigDecimal(amount),
                description);
    }
}
