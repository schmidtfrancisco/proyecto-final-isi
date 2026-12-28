package ar.org.centroblancoynegro.gestion.evaluacion.us77;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-77 · Ver y buscar gastos, ingresos varios y transferencias.
 *
 * Son de caja negra: los gastos, ingresos, transferencias y cheques se cargan
 * con SQL directo; el listado, los detalles y la exportación se piden por HTTP.
 * Todo se carga dentro del mes en curso, que es lo que trae el listado sin fechas.
 *
 * Datos base: Caja, Banco Nación y la cartera de cheques; los medios Efectivo,
 * Transferencia y Cheque; las cuentas del plan Alquileres (ingreso),
 * Mantenimiento y Servicios (gastos); el proveedor Ferretería Ríos.
 *
 * Los botones para registrar y anular y que no se pueda editar van en la lista
 * de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-77 · Ver y buscar gastos, ingresos varios y transferencias")
class US77VerYBuscarMovimientosTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/movements";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    long staffUser;

    long adminUser;

    YearMonth thisMonth;

    long rentals;

    long maintenance;

    long utilities;

    long cashBox;

    long bank;

    long wallet;

    long cash;

    long wire;

    long cheque;

    long hardware;

    /** Para fijar el orden de carga: cada movimiento se registra un minuto después del anterior. */
    Instant clock;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas.
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, financial_accounts, payment_methods, payments, "
                + "cash_transactions, account_transfers, checks, third_parties RESTART IDENTITY CASCADE");
        // El TRUNCATE de accounts vacía también club_settings por CASCADE; el PDF necesita el nombre del club.
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        thisMonth = YearMonth.from(LocalDate.now(CLUB_ZONE));
        clock = Instant.now().minusSeconds(86_400);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        staffUser = userId("secretaria@gmail.com");
        adminUser = userId("admin@gmail.com");
        rename(staffUser, "María", "Gauna");
        rename(adminUser, "Andrea", "Villalba");
        staff = loggedIn("secretaria@gmail.com");

        rentals = account("4.1.9.01.001", "Alquileres", "INCOME");
        maintenance = account("5.1.1.01.001", "Mantenimiento", "EXPENSE");
        utilities = account("5.1.1.02.001", "Servicios", "EXPENSE");
        cashBox = financialAccount("CAJA", "Caja", "CASH", account("1.1.1.01.001", "Caja", "ASSET"));
        bank = financialAccount("BNA", "Banco Nación", "BANK", account("1.1.1.02.001", "Banco Nación", "ASSET"));
        wallet = financialAccount("CARTERA", "Cheques en cartera", "CHECKS", account("1.1.1.03.001", "Valores", "ASSET"));
        cash = paymentMethod("CASH", "Efectivo", "CASH");
        wire = paymentMethod("TRANSFER", "Transferencia", "BANK");
        cheque = paymentMethod("CHECK", "Cheque", "CHECKS");
        hardware = jdbc.queryForObject("INSERT INTO third_parties (legal_name) VALUES ('Ferretería Ríos') RETURNING id",
                Long.class);
    }

    // ------------------------------------------------------------------
    //  Qué se ve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado: sin filtros trae gastos, ingresos y transferencias del mes en curso, del más reciente al más antiguo y, en la misma fecha, del último registrado al primero")
    void listado() {
        String cancelled = expense(day(5), "Compra de pelotas", "38000").cancelled().save();
        String expense = expense(day(10), "Materiales de mantenimiento", "45000").save();
        String income = income(day(12), "Alquiler de cancha", "120000").save();
        String transfer = transfer(day(12), "Depósito de recaudación", "80000").save();
        expense(thisMonth.minusMonths(1).atDay(28), "Del mes pasado", "1000").save();
        expense(thisMonth.plusMonths(1).atDay(1), "Del mes que viene", "1000").save();

        assertThat(keys(list(""))).containsExactly(transfer, income, expense, cancelled);
    }

    @Test
    @DisplayName("Detalle de un gasto o ingreso: tipo, fecha, descripción, importe, cuenta del plan, cuenta financiera, medio, contraparte, comprobante del gasto y estado")
    void detalleDeUnGastoOIngreso() {
        long expense = id(expense(day(13), "Servicio de luz", "83500.50").resultAccount(utilities)
                .financial(bank, wire).party(hardware).document("FACTURA_B", "0004-01187", day(11)).save());
        long income = id(income(day(16), "Alquiler de cancha", "120000").partyName("Liga Amateur Sur").save());

        String body = cashTransaction(expense);
        assertThat((String) JsonPath.read(body, "$.type")).isEqualTo("EXPENSE");
        assertThat((String) JsonPath.read(body, "$.date")).isEqualTo(day(13).toString());
        assertThat((String) JsonPath.read(body, "$.description")).isEqualTo("Servicio de luz");
        assertThat(amount(body, "$.amount")).isEqualByComparingTo("83500.50");
        assertThat((String) JsonPath.read(body, "$.resultAccount.name")).isEqualTo("Servicios");
        assertThat((String) JsonPath.read(body, "$.financialAccount.name")).isEqualTo("Banco Nación");
        assertThat((String) JsonPath.read(body, "$.paymentMethod.name")).isEqualTo("Transferencia");
        assertThat((String) JsonPath.read(body, "$.counterparty")).isEqualTo("Ferretería Ríos");
        assertThat((String) JsonPath.read(body, "$.supplierDocument.type")).isEqualTo("FACTURA_B");
        assertThat((String) JsonPath.read(body, "$.supplierDocument.number")).isEqualTo("0004-01187");
        assertThat((String) JsonPath.read(body, "$.supplierDocument.date")).isEqualTo(day(11).toString());
        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("ACTIVE");

        String other = cashTransaction(income);
        assertThat((String) JsonPath.read(other, "$.type")).isEqualTo("INCOME");
        assertThat((String) JsonPath.read(other, "$.resultAccount.name")).isEqualTo("Alquileres");
        assertThat((String) JsonPath.read(other, "$.counterparty")).isEqualTo("Liga Amateur Sur");
        assertThat((Object) JsonPath.read(other, "$.supplierDocument")).isNull();
    }

    @Test
    @DisplayName("Detalle de una transferencia: fecha, importe, origen, destino, descripción y estado")
    void detalleDeUnaTransferencia() {
        long id = id(transfer(day(14), "Depósito de recaudación semanal", "80000.25").save());

        String body = accountTransfer(id);

        assertThat((String) JsonPath.read(body, "$.date")).isEqualTo(day(14).toString());
        assertThat(amount(body, "$.amount")).isEqualByComparingTo("80000.25");
        assertThat((String) JsonPath.read(body, "$.from.name")).isEqualTo("Caja");
        assertThat((String) JsonPath.read(body, "$.to.name")).isEqualTo("Banco Nación");
        assertThat((String) JsonPath.read(body, "$.description")).isEqualTo("Depósito de recaudación semanal");
        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("Quién registró: el detalle de un gasto, un ingreso y una transferencia trae quién lo registró")
    void quienRegistro() {
        long expense = id(expense(day(10), "Materiales", "1000").createdBy(adminUser).save());
        long income = id(income(day(10), "Alquiler", "1000").save());
        long transfer = id(transfer(day(10), "Depósito", "1000").createdBy(adminUser).save());

        assertThat(((Number) JsonPath.read(cashTransaction(expense), "$.createdBy.id")).longValue()).isEqualTo(adminUser);
        assertThat((String) JsonPath.read(cashTransaction(expense), "$.createdBy.name")).contains("Villalba");
        assertThat(((Number) JsonPath.read(cashTransaction(income), "$.createdBy.id")).longValue()).isEqualTo(staffUser);
        assertThat((String) JsonPath.read(cashTransaction(income), "$.createdBy.name")).contains("Gauna");
        assertThat(((Number) JsonPath.read(accountTransfer(transfer), "$.createdBy.id")).longValue()).isEqualTo(adminUser);
    }

    @Test
    @DisplayName("Movimientos anulados: el detalle trae la fecha, el motivo y quién lo anuló; uno vigente no trae anulación")
    void movimientosAnulados() {
        long expense = id(expense(day(11), "Compra de pelotas", "38000").cancelled().save());
        long transfer = id(transfer(day(11), "Depósito duplicado", "5000").cancelled().save());
        long active = id(expense(day(11), "Materiales", "1000").save());

        for (String body : List.of(cashTransaction(expense), accountTransfer(transfer))) {
            assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("CANCELLED");
            assertThat((String) JsonPath.read(body, "$.cancellation.date")).isEqualTo(day(12).toString());
            assertThat((String) JsonPath.read(body, "$.cancellation.reason")).isEqualTo("Cargado por error");
            assertThat(((Number) JsonPath.read(body, "$.cancellation.by.id")).longValue()).isEqualTo(adminUser);
            assertThat((String) JsonPath.read(body, "$.cancellation.by.name")).contains("Villalba");
        }
        assertThat((Object) JsonPath.read(cashTransaction(active), "$.cancellation")).isNull();
    }

    @Test
    @DisplayName("Los anulados siguen figurando: aparecen en el listado anulados, con su fecha e importe originales")
    void losAnuladosSiguenFigurando() {
        String expense = expense(day(11), "Compra de pelotas", "38000").cancelled().save();
        String transfer = transfer(day(9), "Depósito duplicado", "5000").cancelled().save();

        String body = list("");

        String expenseItem = item(body, expense);
        assertThat((String) JsonPath.read(expenseItem, "$.status")).isEqualTo("CANCELLED");
        assertThat((String) JsonPath.read(expenseItem, "$.date")).isEqualTo(day(11).toString());
        assertThat(amount(expenseItem, "$.amount")).isEqualByComparingTo("38000");
        String transferItem = item(body, transfer);
        assertThat((String) JsonPath.read(transferItem, "$.status")).isEqualTo("CANCELLED");
        assertThat((String) JsonPath.read(transferItem, "$.date")).isEqualTo(day(9).toString());
        assertThat(amount(transferItem, "$.amount")).isEqualByComparingTo("5000");
    }

    @Test
    @DisplayName("Depósito de un cheque: la transferencia del depósito trae el cheque en el listado y en el detalle; una transferencia común, no")
    void depositoDeUnCheque() {
        String deposit = transfer(day(8), "Depósito cheque 4521", "12800").from(wallet).save();
        jdbc.update("INSERT INTO checks (direction, check_number, bank_name, amount, issue_date, due_date, "
                + "received_cash_transaction_id, deposit_transfer_id, status) VALUES ('RECEIVED', '4521', 'Banco Nación', "
                + "12800, ?, ?, ?, ?, 'DEPOSITED')", Date.valueOf(day(1)), Date.valueOf(day(5)),
                id(income(day(2), "Cuota de sponsor", "12800").financial(wallet, cheque).save()), id(deposit));
        String plain = transfer(day(8), "Depósito de recaudación", "80000").save();

        String body = list("");

        assertThat((String) JsonPath.read(item(body, deposit), "$.depositedCheck.number")).isEqualTo("4521");
        assertThat((String) JsonPath.read(item(body, deposit), "$.depositedCheck.bank")).isEqualTo("Banco Nación");
        assertThat((Object) JsonPath.read(item(body, plain), "$.depositedCheck")).isNull();
        assertThat((String) JsonPath.read(accountTransfer(id(deposit)), "$.depositedCheck.number")).isEqualTo("4521");
        assertThat((Object) JsonPath.read(accountTransfer(id(plain)), "$.depositedCheck")).isNull();
    }

    @Test
    @DisplayName("Cheques del movimiento: un ingreso o gasto con cheque trae número y banco de cada cheque; uno en efectivo, ninguno")
    void chequesDelMovimiento() {
        long income = id(income(day(6), "Venta de indumentaria", "22000").financial(wallet, cheque).save());
        jdbc.update("INSERT INTO checks (direction, check_number, bank_name, amount, issue_date, due_date, "
                + "received_cash_transaction_id, status) VALUES ('RECEIVED', '3390', 'Banco Provincia', 22000, ?, ?, ?, "
                + "'IN_PORTFOLIO')", Date.valueOf(day(1)), Date.valueOf(day(20)), income);
        long expense = id(expense(day(7), "Compra de equipamiento", "32000").financial(bank, cheque).save());
        jdbc.update("INSERT INTO checks (direction, check_number, bank_name, amount, issue_date, due_date, "
                + "spent_cash_transaction_id, status) VALUES ('ISSUED', '1203', 'Banco Nación', 32000, ?, ?, ?, "
                + "'DELIVERED')", Date.valueOf(day(7)), Date.valueOf(day(27)), expense);
        long inCash = id(expense(day(7), "Materiales", "1000").save());

        assertThat(JsonPath.<List<String>>read(cashTransaction(income), "$.checks[*].number")).containsExactly("3390");
        assertThat(JsonPath.<List<String>>read(cashTransaction(income), "$.checks[*].bank"))
                .containsExactly("Banco Provincia");
        assertThat(JsonPath.<List<String>>read(cashTransaction(expense), "$.checks[*].number")).containsExactly("1203");
        assertThat(JsonPath.<List<Object>>read(cashTransaction(inCash), "$.checks")).isEmpty();
    }

    @Test
    @DisplayName("Totales: ingresos y gastos con su cantidad y el resultado, sin anulados ni transferencias, del listado filtrado")
    void totales() {
        income(day(16), "Alquiler de cancha", "120000").save();
        income(day(14), "Venta de indumentaria", "220000.50").save();
        income(day(14), "Ingreso anulado", "5000").cancelled().save();
        expense(day(15), "Materiales", "45000").save();
        expense(day(13), "Servicio de luz", "83500").save();
        expense(day(11), "Compra de pelotas", "38000").cancelled().save();
        transfer(day(12), "Depósito", "80000").save();

        String all = list("");
        assertThat(amount(all, "$.totals.income.amount")).isEqualByComparingTo("340000.50");
        assertThat(((Number) JsonPath.read(all, "$.totals.income.count")).intValue()).isEqualTo(2);
        assertThat(amount(all, "$.totals.expense.amount")).isEqualByComparingTo("128500");
        assertThat(((Number) JsonPath.read(all, "$.totals.expense.count")).intValue()).isEqualTo(2);
        assertThat(amount(all, "$.totals.result")).isEqualByComparingTo("211500.50");

        String expenses = list("type=EXPENSE");
        assertThat(amount(expenses, "$.totals.income.amount")).isEqualByComparingTo("0");
        assertThat(((Number) JsonPath.read(expenses, "$.totals.income.count")).intValue()).isZero();
        assertThat(amount(expenses, "$.totals.result")).isEqualByComparingTo("-128500");
    }

    @Test
    @DisplayName("Paginación: de a 25, 50 o 100; las páginas no se repiten y los totales son de todo lo filtrado")
    void paginacion() {
        for (int i = 1; i <= 30; i++) {
            expense(day(1 + i % 20), "Gasto " + i, "1000").save();
        }

        String first = list("page=0&size=25");
        String second = list("page=1&size=25");

        assertThat(JsonPath.<List<Object>>read(first, "$.items")).hasSize(25);
        assertThat(JsonPath.<List<Object>>read(second, "$.items")).hasSize(5);
        assertThat(keys(first)).doesNotContainAnyElementsOf(keys(second));
        assertThat(((Number) JsonPath.read(first, "$.total")).intValue()).isEqualTo(30);
        assertThat(amount(second, "$.totals.expense.amount")).isEqualByComparingTo("30000");
        assertThat(JsonPath.<List<Object>>read(list("page=0&size=50"), "$.items")).hasSize(30);
    }

    // ------------------------------------------------------------------
    //  Buscar y filtrar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Buscar por texto: por descripción, razón social, nombre ocasional o comprobante, vigentes o anulados")
    void buscarPorTexto() {
        String byDescription = transfer(day(10), "Depósito de recaudación semanal", "1000").save();
        String byParty = expense(day(10), "Materiales", "1000").party(hardware).cancelled().save();
        String byName = income(day(10), "Alquiler", "1000").partyName("Liga Amateur Sur").save();
        String byDocument = expense(day(10), "Servicio", "1000").document("FACTURA_A", "0007-99881", day(9)).save();
        income(day(10), "Otra cosa", "1000").save();

        assertThat(keys(list("search=recaudaci"))).containsExactly(byDescription);
        assertThat(keys(list("search=ferreter"))).containsExactly(byParty);
        assertThat(keys(list("search=amateur"))).containsExactly(byName);
        assertThat(keys(list("search=99881"))).containsExactly(byDocument);
    }

    @Test
    @DisplayName("Buscar con estado elegido: si filtré por estado, la búsqueda se limita a ese estado")
    void buscarConEstadoElegido() {
        expense(day(10), "Compra de pelotas", "1000").cancelled().save();
        String active = expense(day(11), "Compra de pelotas nuevas", "1000").save();

        assertThat(keys(list("search=pelotas&status=ACTIVE"))).containsExactly(active);
    }

    @Test
    @DisplayName("Filtrar por fechas: solo los de ese rango, con las dos fechas incluidas, también fuera del mes en curso")
    void filtrarPorFechas() {
        LocalDate from = thisMonth.minusMonths(1).atDay(20);
        LocalDate to = thisMonth.atDay(5);
        expense(from.minusDays(1), "Antes", "1000").save();
        String first = expense(from, "Primero", "1000").save();
        String middle = transfer(thisMonth.atDay(1), "En el medio", "1000").save();
        String last = income(to, "Último", "1000").save();
        income(to.plusDays(1), "Después", "1000").save();

        assertThat(keys(list("dateFrom=" + from + "&dateTo=" + to))).containsExactly(last, middle, first);
    }

    @Test
    @DisplayName("Filtrar por tipo: uno o varios de gastos, ingresos y transferencias")
    void filtrarPorTipo() {
        String expense = expense(day(10), "Gasto", "1000").save();
        String income = income(day(11), "Ingreso", "1000").save();
        String transfer = transfer(day(12), "Transferencia", "1000").save();

        assertThat(keys(list("type=TRANSFER"))).containsExactly(transfer);
        assertThat(keys(list("type=EXPENSE&type=INCOME"))).containsExactly(income, expense);
    }

    @Test
    @DisplayName("Filtrar por cuenta financiera: gastos e ingresos de esa cuenta y transferencias que salen o entran a ella")
    void filtrarPorCuentaFinanciera() {
        String inCash = expense(day(10), "En caja", "1000").save();
        expense(day(11), "En banco", "1000").financial(bank, wire).save();
        String out = transfer(day(12), "Sale de caja", "1000").save();
        String in = transfer(day(13), "Entra a caja", "1000").from(bank).to(cashBox).save();
        transfer(day(14), "Banco a cartera", "1000").from(bank).to(wallet).save();

        assertThat(keys(list("financialAccountId=" + cashBox))).containsExactly(in, out, inCash);
    }

    @Test
    @DisplayName("Filtrar por cuenta del plan: solo gastos e ingresos imputados a ella, ninguna transferencia")
    void filtrarPorCuentaDelPlan() {
        String light = expense(day(10), "Luz", "1000").resultAccount(utilities).save();
        expense(day(11), "Materiales", "1000").save();
        String rent = income(day(12), "Alquiler", "1000").save();
        transfer(day(13), "Depósito", "1000").save();

        assertThat(keys(list("resultAccountId=" + utilities))).containsExactly(light);
        assertThat(keys(list("resultAccountId=" + utilities + "&resultAccountId=" + rentals))).containsExactly(rent, light);
    }

    @Test
    @DisplayName("Filtrar por medio: solo gastos e ingresos con ese medio, ninguna transferencia")
    void filtrarPorMedio() {
        String byWire = expense(day(10), "Luz", "1000").financial(bank, wire).save();
        expense(day(11), "Materiales", "1000").save();
        transfer(day(12), "Depósito", "1000").save();

        assertThat(keys(list("paymentMethodId=" + wire))).containsExactly(byWire);
    }

    @Test
    @DisplayName("Filtrar por estado: vigentes o anulados, de gastos, ingresos y transferencias")
    void filtrarPorEstado() {
        String cancelledExpense = expense(day(10), "Gasto anulado", "1000").cancelled().save();
        String cancelledTransfer = transfer(day(11), "Transferencia anulada", "1000").cancelled().save();
        String active = income(day(12), "Ingreso vigente", "1000").save();

        assertThat(keys(list("status=CANCELLED"))).containsExactly(cancelledTransfer, cancelledExpense);
        assertThat(keys(list("status=ACTIVE"))).containsExactly(active);
    }

    @Test
    @DisplayName("Filtros combinados: solo los movimientos que cumplen todas las condiciones")
    void filtrosCombinados() {
        String match = expense(day(10), "Compra de pintura", "1000").save();
        expense(day(11), "Compra de pintura", "1000").cancelled().save();
        expense(day(12), "Compra de pintura", "1000").financial(bank, wire).save();
        income(day(13), "Compra de pintura", "1000").save();
        expense(day(14), "Compra de pelotas", "1000").save();

        String body = list("search=pintura&type=EXPENSE&status=ACTIVE&financialAccountId=" + cashBox
                + "&paymentMethodId=" + cash);

        assertThat(keys(body)).containsExactly(match);
    }

    @Test
    @DisplayName("Sin resultados: lista vacía, total 0 y totales en cero")
    void sinResultados() {
        expense(day(10), "Materiales", "1000").save();

        String body = list("search=Inexistente");

        assertThat(JsonPath.<List<Object>>read(body, "$.items")).isEmpty();
        assertThat(((Number) JsonPath.read(body, "$.total")).intValue()).isZero();
        assertThat(amount(body, "$.totals.income.amount")).isEqualByComparingTo("0");
        assertThat(amount(body, "$.totals.expense.amount")).isEqualByComparingTo("0");
        assertThat(amount(body, "$.totals.result")).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------
    //  Exportar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Exportar a Excel: los mismos movimientos que el filtro y los importes como números con miles y dos decimales")
    void exportarAExcel() throws IOException {
        expense(day(10), "Materiales de mantenimiento", "1234567.50").save();
        income(day(11), "Alquiler de cancha", "120000").save();
        transfer(day(12), "Depósito de recaudación", "80000").save();

        HttpResponse<byte[]> file = new Downloader("secretaria@gmail.com")
                .get(URL + "/export?format=xlsx&type=EXPENSE&type=INCOME");

        assertThat(file.statusCode()).isEqualTo(200);
        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file.body()))) {
            assertThat(text(workbook)).contains("Materiales de mantenimiento", "Alquiler de cancha")
                    .doesNotContain("Depósito de recaudación");
            Cell amountCell = numericCellIn(rowWith(workbook, "Materiales de mantenimiento"));
            assertThat(amountCell.getNumericCellValue()).isEqualTo(1234567.50);
            assertThat(amountCell.getCellStyle().getDataFormatString()).contains("#,##0").contains(".00");
        }
    }

    @Test
    @DisplayName("Exportar a PDF: los mismos movimientos que el filtro")
    void exportarAPdf() throws IOException {
        expense(day(10), "Materiales de mantenimiento", "45000").save();
        income(day(11), "Alquiler de cancha", "120000").save();
        transfer(day(12), "Depósito de recaudación", "80000").save();

        HttpResponse<byte[]> file = new Downloader("secretaria@gmail.com").get(URL + "/export?format=pdf&type=TRANSFER");

        assertThat(file.statusCode()).isEqualTo(200);
        try (PDDocument pdf = Loader.loadPDF(file.body())) {
            String text = new PDFTextStripper().getText(pdf);
            assertThat(text).contains("Depósito de recaudación")
                    .doesNotContain("Materiales de mantenimiento", "Alquiler de cancha");
        }
    }

    // ------------------------------------------------------------------
    //  No escribe nada, permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Consultar no modifica: después de listar, buscar, ver detalles y exportar, los movimientos quedan iguales")
    void consultarNoModifica() {
        long expense = id(expense(day(10), "Materiales", "45000").save());
        long transfer = id(transfer(day(11), "Depósito", "80000").cancelled().save());
        List<Map<String, Object>> transactions = jdbc.queryForList("SELECT * FROM cash_transactions ORDER BY id");
        List<Map<String, Object>> transfers = jdbc.queryForList("SELECT * FROM account_transfers ORDER BY id");

        list("");
        list("search=mat&status=ACTIVE&type=EXPENSE");
        staff.get("/api/cash-transactions/" + expense);
        staff.get("/api/account-transfers/" + transfer);
        new Downloader("secretaria@gmail.com").get(URL + "/export?format=xlsx");

        assertThat(jdbc.queryForList("SELECT * FROM cash_transactions ORDER BY id")).isEqualTo(transactions);
        assertThat(jdbc.queryForList("SELECT * FROM account_transfers ORDER BY id")).isEqualTo(transfers);
    }

    @Test
    @DisplayName("Secretaría, administrador y contador ven y exportan; portero, profesor, socio y cobrador reciben FORBIDDEN")
    void permisos() {
        long expense = id(expense(day(10), "Materiales", "1000").save());
        long transfer = id(transfer(day(10), "Depósito", "1000").save());
        for (String email : List.of("admin@gmail.com", "accountant@gmail.com")) {
            if (email.startsWith("accountant")) {
                data.createUser(email, PASSWORD_HASH, true, "ACCOUNTANT");
            }
            Client client = loggedIn(email);
            assertThat(client.get(URL).statusCode()).as(email).isEqualTo(200);
            assertThat(client.get("/api/cash-transactions/" + expense).statusCode()).as(email).isEqualTo(200);
            assertThat(client.get("/api/account-transfers/" + transfer).statusCode()).as(email).isEqualTo(200);
            assertThat(new Downloader(email).get(URL + "/export?format=xlsx").statusCode()).as(email).isEqualTo(200);
        }
        for (String role : List.of("GATEKEEPER", "TEACHER", "MEMBER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Client client = loggedIn(email);
            Errors.verify(client.get(URL), 403, "FORBIDDEN");
            Errors.verify(client.get("/api/cash-transactions/" + expense), 403, "FORBIDDEN");
            Errors.verify(client.get("/api/account-transfers/" + transfer), 403, "FORBIDDEN");
            Errors.verify(client.get(URL + "/export?format=pdf"), 403, "FORBIDDEN");
        }
    }

    @Test
    @DisplayName("Filtros inválidos: tipo, estado, tamaño de página, formato o rango invertido responden VALIDATION_ERROR")
    void filtrosInvalidos() {
        assertThat(invalidFields("type=CHEQUE")).contains("type");
        assertThat(invalidFields("status=BORRADO")).contains("status");
        assertThat(invalidFields("size=30")).contains("size");
        assertThat(invalidFields("dateFrom=" + day(20) + "&dateTo=" + day(10))).containsAnyOf("dateFrom", "dateTo");
        HttpResponse<String> format = staff.get(URL + "/export?format=csv");
        Errors.verify(format, 400, "VALIDATION_ERROR");
        assertThat(JsonPath.<List<String>>read(format.body(), "$.details.fields")).contains("format");
    }

    @Test
    @DisplayName("Movimiento inexistente: el detalle responde CASH_TRANSACTION_NOT_FOUND o ACCOUNT_TRANSFER_NOT_FOUND")
    void movimientoInexistente() {
        Errors.verify(staff.get("/api/cash-transactions/99999"), 404, "CASH_TRANSACTION_NOT_FOUND");
        Errors.verify(staff.get("/api/account-transfers/99999"), 404, "ACCOUNT_TRANSFER_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL), 401, "UNAUTHENTICATED");
        Errors.verify(new Client(port).get("/api/cash-transactions/1"), 401, "UNAUTHENTICATED");
        Errors.verify(new Client(port).get("/api/account-transfers/1"), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de HTTP
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private String list(String query) {
        HttpResponse<String> response = staff.get(URL + (query.isEmpty() ? "" : "?" + query));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    private String cashTransaction(long id) {
        HttpResponse<String> response = staff.get("/api/cash-transactions/" + id);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    private String accountTransfer(long id) {
        HttpResponse<String> response = staff.get("/api/account-transfers/" + id);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    private List<String> invalidFields(String query) {
        HttpResponse<String> response = staff.get(URL + "?" + query);
        Errors.verify(response, 400, "VALIDATION_ERROR");
        return JsonPath.read(response.body(), "$.details.fields");
    }

    /** Cada ítem como «TIPO:id», porque un gasto y una transferencia pueden tener el mismo id. */
    private static List<String> keys(String body) {
        List<Map<String, Object>> items = JsonPath.read(body, "$.items");
        return items.stream().map(i -> i.get("type") + ":" + ((Number) i.get("id")).longValue()).toList();
    }

    /** El ítem del listado con esa clave «TIPO:id», como JSON. */
    private static String item(String body, String key) {
        String[] parts = key.split(":");
        List<Map<String, Object>> found = JsonPath.read(body,
                "$.items[?(@.type == '" + parts[0] + "' && @.id == " + parts[1] + ")]");
        assertThat(found).as("el movimiento %s en el listado", key).hasSize(1);
        return JsonPath.parse(found.get(0)).jsonString();
    }

    private static long id(String key) {
        return Long.parseLong(key.split(":")[1]);
    }

    private static BigDecimal amount(String body, String path) {
        return new BigDecimal(JsonPath.read(body, path).toString());
    }

    // ------------------------------------------------------------------
    //  Ayudas de Excel
    // ------------------------------------------------------------------

    private static String text(Workbook workbook) {
        DataFormatter formatter = new DataFormatter();
        StringBuilder text = new StringBuilder();
        for (Sheet sheet : workbook) {
            for (Row row : sheet) {
                for (Cell cell : row) {
                    text.append(formatter.formatCellValue(cell)).append(' ');
                }
                text.append('\n');
            }
        }
        return text.toString();
    }

    /** La fila, en cualquier hoja, con una celda de texto que contiene ese texto. */
    private static Row rowWith(Workbook workbook, String content) {
        for (Sheet sheet : workbook) {
            for (Row row : sheet) {
                for (Cell cell : row) {
                    if (cell.getCellType() == CellType.STRING && cell.getStringCellValue().contains(content)) {
                        return row;
                    }
                }
            }
        }
        throw new AssertionError("No hay ninguna fila con «" + content + "»");
    }

    /** La celda de importe de la fila: numérica, que no es fecha y con formato de dos decimales. */
    private static Cell numericCellIn(Row row) {
        Cell found = null;
        for (Cell cell : row) {
            if (cell.getCellType() == CellType.NUMERIC && !DateUtil.isCellDateFormatted(cell)
                    && cell.getCellStyle().getDataFormatString().contains("0.00")) {
                found = cell;
            }
        }
        assertThat(found).as("una celda de importe con decimales en la fila").isNotNull();
        return found;
    }

    // ------------------------------------------------------------------
    //  Ayudas de datos
    // ------------------------------------------------------------------

    private LocalDate day(int day) {
        return thisMonth.atDay(day);
    }

    private long userId(String email) {
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private void rename(long user, String firstName, String lastName) {
        jdbc.update("UPDATE people SET first_name = ?, last_name = ? WHERE id = (SELECT person_id FROM users WHERE id = ?)",
                firstName, lastName, user);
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

    private Timestamp nextRegistration() {
        clock = clock.plusSeconds(60);
        return Timestamp.from(clock);
    }

    /** Un gasto en efectivo desde la caja, imputado a Mantenimiento. */
    private Tx expense(LocalDate date, String description, String amount) {
        return new Tx("EXPENSE", date, description, amount, maintenance);
    }

    /** Un ingreso vario en efectivo a la caja, imputado a Alquileres. */
    private Tx income(LocalDate date, String description, String amount) {
        return new Tx("INCOME", date, description, amount, rentals);
    }

    /** Una transferencia de la caja al Banco Nación. */
    private Transfer transfer(LocalDate date, String description, String amount) {
        return new Transfer(date, description, amount);
    }

    /** Arma un gasto o ingreso vario y lo guarda con save(); devuelve «EXPENSE:id» o «INCOME:id». */
    private final class Tx {

        private final String direction;
        private final LocalDate date;
        private final String description;
        private final BigDecimal amount;
        private long resultAccount;
        private long financial = cashBox;
        private long method = cash;
        private Long party;
        private String partyName;
        private String documentType;
        private String documentNumber;
        private LocalDate documentDate;
        private boolean cancelled;
        private long createdBy = staffUser;

        Tx(String direction, LocalDate date, String description, String amount, long resultAccount) {
            this.direction = direction;
            this.date = date;
            this.description = description;
            this.amount = new BigDecimal(amount);
            this.resultAccount = resultAccount;
        }

        Tx resultAccount(long id) {
            resultAccount = id;
            return this;
        }

        Tx financial(long account, long paymentMethod) {
            financial = account;
            method = paymentMethod;
            return this;
        }

        Tx party(long id) {
            party = id;
            return this;
        }

        Tx partyName(String name) {
            partyName = name;
            return this;
        }

        Tx document(String type, String number, LocalDate on) {
            documentType = type;
            documentNumber = number;
            documentDate = on;
            return this;
        }

        Tx cancelled() {
            cancelled = true;
            return this;
        }

        Tx createdBy(long user) {
            createdBy = user;
            return this;
        }

        String save() {
            long id = jdbc.queryForObject("INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                    + "payment_method_id, transaction_date, description, total_amount, third_party_id, third_party_name, "
                    + "document_type, document_number, document_date, status, cancelled_on, cancelled_reason, "
                    + "cancelled_by_user_id, created_by_user_id, created_at) VALUES (?::transaction_direction, ?, ?, ?, ?, "
                    + "?, ?, ?, ?, ?::fiscal_document_type, ?, ?, ?::record_status, ?, ?, ?, ?, ?) RETURNING id",
                    Long.class, direction, resultAccount, financial, method, Date.valueOf(date), description, amount,
                    party, partyName, documentType, documentNumber, documentDate == null ? null : Date.valueOf(documentDate),
                    cancelled ? "CANCELLED" : "ACTIVE", cancelled ? Date.valueOf(date.plusDays(1)) : null,
                    cancelled ? "Cargado por error" : null, cancelled ? adminUser : null, createdBy, nextRegistration());
            return direction + ":" + id;
        }
    }

    /** Arma una transferencia y la guarda con save(); devuelve «TRANSFER:id». */
    private final class Transfer {

        private final LocalDate date;
        private final String description;
        private final BigDecimal amount;
        private long from = cashBox;
        private long to = bank;
        private boolean cancelled;
        private long createdBy = staffUser;

        Transfer(LocalDate date, String description, String amount) {
            this.date = date;
            this.description = description;
            this.amount = new BigDecimal(amount);
        }

        Transfer from(long account) {
            from = account;
            return this;
        }

        Transfer to(long account) {
            to = account;
            return this;
        }

        Transfer cancelled() {
            cancelled = true;
            return this;
        }

        Transfer createdBy(long user) {
            createdBy = user;
            return this;
        }

        String save() {
            long id = jdbc.queryForObject("INSERT INTO account_transfers (from_financial_account_id, to_financial_account_id, "
                    + "transfer_date, amount, description, status, cancelled_on, cancelled_reason, cancelled_by_user_id, "
                    + "created_by_user_id, created_at) VALUES (?, ?, ?, ?, ?, ?::record_status, ?, ?, ?, ?, ?) RETURNING id",
                    Long.class, from, to, Date.valueOf(date), amount, description, cancelled ? "CANCELLED" : "ACTIVE",
                    cancelled ? Date.valueOf(date.plusDays(1)) : null, cancelled ? "Cargado por error" : null,
                    cancelled ? adminUser : null, createdBy, nextRegistration());
            return "TRANSFER:" + id;
        }
    }

    /** Un navegador que descarga archivos: el cliente de soporte lee las respuestas como texto. */
    private final class Downloader {

        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);

        private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();

        Downloader(String email) {
            send(HttpRequest.newBuilder(uri("/api/auth/me")).GET().build(), HttpResponse.BodyHandlers.discarding());
            String token = cookies.getCookieStore().getCookies().stream()
                    .filter(c -> c.getName().equals("XSRF-TOKEN")).map(HttpCookie::getValue).findFirst().orElse("");
            String form = "email=" + URLEncoder.encode(email, StandardCharsets.UTF_8) + "&password="
                    + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
            HttpResponse<Void> login = send(HttpRequest.newBuilder(uri("/api/auth/login"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-XSRF-TOKEN", token)
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.discarding());
            assertThat(login.statusCode()).as("ingreso de %s", email).isEqualTo(204);
        }

        HttpResponse<byte[]> get(String path) {
            return send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        }

        private URI uri(String path) {
            return URI.create("http://localhost:" + port + path);
        }

        private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            try {
                return http.send(request, handler);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
