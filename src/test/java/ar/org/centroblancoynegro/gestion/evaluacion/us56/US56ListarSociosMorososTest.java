package ar.org.centroblancoynegro.gestion.evaluacion.us56;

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
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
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
 * Tests ocultos de la US-56 · Listar socios morosos.
 *
 * Son de caja negra: socios y cargos se cargan con SQL directo, con
 * vencimientos relativos a hoy en la zona horaria del club, y la lista, el
 * detalle y la exportación se piden por HTTP. La tolerancia es de 10 días.
 *
 * Que se informe «sin morosos» o «sin resultados», que no se pueda exportar
 * sin resultados y las acciones de la lista son de la pantalla y van en la
 * lista de verificación; acá se prueba la respuesta en la que se apoyan.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-56 · Listar socios morosos")
class US56ListarSociosMorososTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/delinquents";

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

    long activo;

    long cadete;

    long concept;

    int nextPeriod;

    int nextMemberNumber;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (cargos, cobros, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billing_periods, "
                + "billable_concepts, payment_methods, financial_accounts, payments RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name, grace_period_days) VALUES (1, 'Centro Blanco y Negro', 10) "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro', grace_period_days = 10");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staffUser = jdbc.queryForObject("SELECT id FROM users WHERE email = 'secretaria@gmail.com'", Long.class);
        staff = loggedIn("secretaria@gmail.com");

        incomeAccount = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, "
                + "is_active) VALUES ('4.1.1.01.001', 'Cuotas sociales', 'INCOME', true, true) RETURNING id", Long.class);
        activo = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, incomeAccount);
        cadete = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Cadete', true, ?) RETURNING id", Long.class, incomeAccount);
        concept = jdbc.queryForObject("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VARIOS', 'Varios', ?) RETURNING id", Long.class, incomeAccount);
        nextPeriod = 0;
        nextMemberNumber = 5601;
    }

    // ------------------------------------------------------------------
    //  Quién aparece
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Morosos: un socio con un cargo vencido hace 11 días aparece")
    void morosos() {
        long moroso = member("Juana", "Peralta", activo, "ACTIVE");
        pending(moroso, today.minusDays(11), "15000");

        assertThat(ids(list(""))).containsExactly(moroso);
    }

    @Test
    @DisplayName("En tolerancia no: vencido hace 10 días (el último día de tolerancia) no aparece")
    void enToleranciaNo() {
        long inGrace = member("Juana", "Peralta", activo, "ACTIVE");
        pending(inGrace, today.minusDays(10), "15000");
        long moroso = member("Tomás", "Domínguez", activo, "ACTIVE");
        pending(moroso, today.minusDays(11), "15000");

        assertThat(ids(list(""))).containsExactly(moroso);
    }

    @Test
    @DisplayName("Deuda ya pagada no: con su único cargo vencido pagado, no aparece")
    void deudaYaPagadaNo() {
        long paidUp = member("Juana", "Peralta", activo, "ACTIVE");
        paid(paidUp, today.minusDays(40));

        assertThat(ids(list(""))).isEmpty();
    }

    @Test
    @DisplayName("Socios dados de baja: un moroso dado de baja aparece, marcado como dado de baja")
    void sociosDadosDeBaja() {
        long gone = member("Néstor", "Cabrera", activo, "INACTIVE");
        pending(gone, today.minusDays(30), "15000");

        String body = list("");

        assertThat(ids(body)).containsExactly(gone);
        assertThat((String) JsonPath.read(item(body, gone), "$.memberStatus")).isEqualTo("INACTIVE");
    }

    // ------------------------------------------------------------------
    //  Qué se ve
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Detalle de cada socio: nombre, número, categoría, días de atraso y vencimiento más viejo")
    void detalleDeCadaSocio() {
        long ledesma = member("Ramiro", "Ledesma", cadete, "ACTIVE");
        pending(ledesma, today.minusDays(96), "6000");
        pending(ledesma, today.minusDays(30), "6000");

        String item = item(list(""), ledesma);

        assertThat((String) JsonPath.read(item, "$.name")).contains("Ledesma").contains("Ramiro");
        assertThat(((Number) JsonPath.read(item, "$.memberNumber")).intValue()).isEqualTo(5601);
        assertThat((String) JsonPath.read(item, "$.category")).isEqualTo("Cadete");
        assertThat(((Number) JsonPath.read(item, "$.daysOverdue")).intValue()).isEqualTo(96);
        assertThat((String) JsonPath.read(item, "$.oldestDueDate")).isEqualTo(today.minusDays(96).toString());
    }

    @Test
    @DisplayName("Deuda vencida: suma todos los cargos vencidos, también los que todavía están en tolerancia")
    void deudaVencida() {
        long moroso = member("Juana", "Peralta", activo, "ACTIVE");
        pending(moroso, today.minusDays(40), "15000");
        pending(moroso, today.minusDays(5), "3500");

        assertThat(amount(item(list(""), moroso), "$.overdueAmount")).isEqualByComparingTo("18500");
    }

    @Test
    @DisplayName("Adelantados no suman a lo vencido: los cargos que todavía no vencieron quedan fuera de la deuda vencida")
    void adelantadosNoSumanALoVencido() {
        long moroso = member("Juana", "Peralta", activo, "ACTIVE");
        pending(moroso, today.minusDays(40), "15000");
        pending(moroso, today, "9000");
        pending(moroso, today.plusDays(20), "9000");

        assertThat(amount(item(list(""), moroso), "$.overdueAmount")).isEqualByComparingTo("15000");
    }

    @Test
    @DisplayName("Total pendiente: suma todos los pendientes, vencidos o no, y no los pagados ni anulados")
    void totalPendiente() {
        long moroso = member("Juana", "Peralta", activo, "ACTIVE");
        pending(moroso, today.minusDays(40), "15000");
        pending(moroso, today.plusDays(20), "9000");
        paid(moroso, today.minusDays(70));
        cancelled(moroso, today.minusDays(70));

        String item = item(list(""), moroso);

        assertThat(amount(item, "$.pendingAmount")).isEqualByComparingTo("24000");
        assertThat(amount(item, "$.overdueAmount")).isEqualByComparingTo("15000");
    }

    @Test
    @DisplayName("A quién reclamar: la persona a la que se le emitieron los cargos vencidos, con su teléfono y su correo")
    void aQuienReclamar() {
        long cadet = member("Valentina", "Pereyra", cadete, "ACTIVE");
        long mother = person("Silvia", "Ferreyra", "351 408 6631", "silvia.ferreyra@correo.com");
        pendingTo(cadet, mother, today.minusDays(72), "15000");

        String item = item(list(""), cadet);

        assertThat(ids(item, "$.claimTo[*].personId")).containsExactly(mother);
        assertThat((String) JsonPath.read(item, "$.claimTo[0].name")).contains("Ferreyra");
        assertThat((String) JsonPath.read(item, "$.claimTo[0].phone")).isEqualTo("351 408 6631");
        assertThat((String) JsonPath.read(item, "$.claimTo[0].email")).isEqualTo("silvia.ferreyra@correo.com");
    }

    @Test
    @DisplayName("Varios reclamados: con cargos vencidos emitidos a dos personas, aparecen las dos, una vez cada una")
    void variosReclamados() {
        long cadet = member("Valentina", "Pereyra", cadete, "ACTIVE");
        long mother = person("Silvia", "Ferreyra", null, null);
        long father = person("Raúl", "Pereyra", null, null);
        pendingTo(cadet, mother, today.minusDays(72), "15000");
        pendingTo(cadet, mother, today.minusDays(40), "15000");
        pendingTo(cadet, father, today.minusDays(20), "9000");

        assertThat(ids(item(list(""), cadet), "$.claimTo[*].personId")).containsExactlyInAnyOrder(mother, father);
    }

    @Test
    @DisplayName("Qué debe: el detalle trae los cargos pendientes, primero los vencidos del más viejo al más nuevo y después los no vencidos")
    void queDebe() {
        long moroso = member("Juana", "Peralta", activo, "ACTIVE");
        long mother = person("Silvia", "Ferreyra", null, null);
        long newer = pending(moroso, today.minusDays(20), "3000");
        long future = pending(moroso, today.plusDays(15), "9000");
        long older = pendingTo(moroso, mother, today.minusDays(50), "15000");
        paid(moroso, today.minusDays(80));

        HttpResponse<String> response = staff.get(URL + "/" + moroso);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        String body = response.body();
        assertThat(ids(body, "$.charges[*].id")).containsExactly(older, newer, future);
        assertThat(JsonPath.<List<Boolean>>read(body, "$.charges[*].overdue")).containsExactly(true, true, false);
        assertThat(JsonPath.<List<String>>read(body, "$.charges[*].dueDate")).containsExactly(
                today.minusDays(50).toString(), today.minusDays(20).toString(), today.plusDays(15).toString());
        assertThat(amount(body, "$.charges[0].amount")).isEqualByComparingTo("15000");
        assertThat(((Number) JsonPath.read(body, "$.charges[0].billedTo.id")).longValue()).isEqualTo(mother);
        assertThat((String) JsonPath.read(body, "$.charges[0].description")).isNotBlank();
        assertThat((Object) JsonPath.read(body, "$.charges[0].period.year")).isNotNull();
        assertThat(amount(body, "$.overdueAmount")).isEqualByComparingTo("18000");
    }

    @Test
    @DisplayName("Total: cantidad de socios, deuda vencida y total pendiente de todo lo filtrado, no solo de la página")
    void total() {
        for (int i = 0; i < 30; i++) {
            long moroso = member("Socio", "Número " + i, activo, "ACTIVE");
            pending(moroso, today.minusDays(20 + i), "1000");
            pending(moroso, today.plusDays(10), "500");
        }

        String body = list("page=0&size=25");

        assertThat(JsonPath.<List<Object>>read(body, "$.items")).hasSize(25);
        assertThat(((Number) JsonPath.read(body, "$.totals.members")).intValue()).isEqualTo(30);
        assertThat(amount(body, "$.totals.overdueAmount")).isEqualByComparingTo("30000");
        assertThat(amount(body, "$.totals.pendingAmount")).isEqualByComparingTo("45000");
        String filtered = list("minDays=40");
        assertThat(((Number) JsonPath.read(filtered, "$.totals.members")).intValue()).isEqualTo(10);
        assertThat(amount(filtered, "$.totals.overdueAmount")).isEqualByComparingTo("10000");
    }

    @Test
    @DisplayName("Sin morosos: con socios al día o en tolerancia, la lista viene vacía y los totales en cero")
    void sinMorosos() {
        pending(member("Juana", "Peralta", activo, "ACTIVE"), today.minusDays(5), "15000");

        String body = list("");

        assertThat(JsonPath.<List<Object>>read(body, "$.items")).isEmpty();
        assertThat(((Number) JsonPath.read(body, "$.total")).intValue()).isZero();
        assertThat(((Number) JsonPath.read(body, "$.totals.members")).intValue()).isZero();
        assertThat(amount(body, "$.totals.overdueAmount")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Paginación: de a 25, 50 o 100, y las páginas no repiten socios")
    void paginacion() {
        for (int i = 0; i < 30; i++) {
            pending(member("Socio", "Número " + i, activo, "ACTIVE"), today.minusDays(20 + i), "1000");
        }

        String first = list("page=0&size=25");
        String second = list("page=1&size=25");

        assertThat(JsonPath.<List<Object>>read(first, "$.items")).hasSize(25);
        assertThat(JsonPath.<List<Object>>read(second, "$.items")).hasSize(5);
        assertThat(ids(first)).doesNotContainAnyElementsOf(ids(second));
        assertThat(((Number) JsonPath.read(first, "$.total")).intValue()).isEqualTo(30);
        assertThat(JsonPath.<List<Object>>read(list("page=0&size=50"), "$.items")).hasSize(30);
    }

    @Test
    @DisplayName("Sin resultados: hay morosos pero ninguno cumple los filtros; lista vacía y totales en cero")
    void sinResultados() {
        pending(member("Juana", "Peralta", activo, "ACTIVE"), today.minusDays(30), "15000");

        String body = list("search=Inexistente");

        assertThat(JsonPath.<List<Object>>read(body, "$.items")).isEmpty();
        assertThat(((Number) JsonPath.read(body, "$.totals.members")).intValue()).isZero();
    }

    // ------------------------------------------------------------------
    //  Ordenar y filtrar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Orden por defecto: más días de atraso primero; con los mismos días, por apellido y nombre")
    void ordenPorDefecto() {
        long paz = member("Joaquín", "Paz", activo, "ACTIVE");
        long benitez = member("Lucía", "Benítez", activo, "ACTIVE");
        long aguirre = member("Diego", "Aguirre", activo, "ACTIVE");
        long ledesma = member("Ramiro", "Ledesma", activo, "ACTIVE");
        pending(paz, today.minusDays(30), "1000");
        pending(benitez, today.minusDays(30), "1000");
        pending(aguirre, today.minusDays(15), "1000");
        pending(ledesma, today.minusDays(96), "1000");

        assertThat(ids(list(""))).containsExactly(ledesma, benitez, paz, aguirre);
    }

    @Test
    @DisplayName("Ordenar por cualquier columna: socio, categoría, días, deuda vencida y total pendiente, en los dos sentidos, desempatando por apellido")
    void ordenarPorCualquierColumna() {
        long ledesma = member("Ramiro", "Ledesma", cadete, "ACTIVE");
        long benitez = member("Lucía", "Benítez", activo, "ACTIVE");
        long paz = member("Joaquín", "Paz", activo, "ACTIVE");
        pending(ledesma, today.minusDays(96), "48000");
        pending(ledesma, today.plusDays(10), "6000");
        pending(benitez, today.minusDays(84), "30000");
        pending(benitez, today.plusDays(10), "30000");
        pending(paz, today.minusDays(65), "22500");

        assertThat(ids(list("sort=name&direction=asc"))).containsExactly(benitez, ledesma, paz);
        assertThat(ids(list("sort=name&direction=desc"))).containsExactly(paz, ledesma, benitez);
        assertThat(ids(list("sort=category&direction=asc"))).containsExactly(benitez, paz, ledesma);
        assertThat(ids(list("sort=category&direction=desc"))).containsExactly(ledesma, benitez, paz);
        assertThat(ids(list("sort=daysOverdue&direction=asc"))).containsExactly(paz, benitez, ledesma);
        assertThat(ids(list("sort=overdueAmount&direction=desc"))).containsExactly(ledesma, benitez, paz);
        assertThat(ids(list("sort=overdueAmount&direction=asc"))).containsExactly(paz, benitez, ledesma);
        assertThat(ids(list("sort=pendingAmount&direction=desc"))).containsExactly(benitez, ledesma, paz);
    }

    @Test
    @DisplayName("El orden se mantiene: con un orden elegido, las páginas siguen ese orden y la exportación también")
    void elOrdenSeMantiene() throws IOException {
        for (int i = 0; i < 30; i++) {
            pending(member("Socio", String.format("Apellido %02d", i), activo, "ACTIVE"), today.minusDays(20 + i),
                    String.valueOf(1000 + i * 10));
        }

        List<Long> first = ids(list("sort=overdueAmount&direction=asc&page=0&size=25"));
        List<Long> second = ids(list("sort=overdueAmount&direction=asc&page=1&size=25"));
        List<Long> all = ids(list("sort=overdueAmount&direction=asc&page=0&size=50"));

        assertThat(all.subList(0, 25)).isEqualTo(first);
        assertThat(all.subList(25, 30)).isEqualTo(second);
        HttpResponse<byte[]> file = new Downloader("secretaria@gmail.com")
                .get(URL + "/export?format=xlsx&sort=overdueAmount&direction=asc");
        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file.body()))) {
            String text = text(workbook);
            assertThat(text.indexOf("Apellido 00")).isPositive().isLessThan(text.indexOf("Apellido 29"));
        }
    }

    @Test
    @DisplayName("Buscar por nombre: por nombre, apellido o número de socio")
    void buscarPorNombre() {
        long peralta = member("Juana", "Peralta", activo, "ACTIVE");
        long dominguez = member("Tomás", "Domínguez", activo, "ACTIVE");
        pending(peralta, today.minusDays(30), "1000");
        pending(dominguez, today.minusDays(30), "1000");

        assertThat(ids(list("search=Peralta"))).containsExactly(peralta);
        assertThat(ids(list("search=Tomás"))).containsExactly(dominguez);
        assertThat(ids(list("search=5601"))).containsExactly(peralta);
    }

    @Test
    @DisplayName("Días mínimos de atraso: solo los que tienen al menos esa cantidad de días, el borde incluido")
    void diasMinimosDeAtraso() {
        long thirty = member("Juana", "Peralta", activo, "ACTIVE");
        long twentyNine = member("Tomás", "Domínguez", activo, "ACTIVE");
        long sixty = member("Ana", "Ríos", activo, "ACTIVE");
        pending(thirty, today.minusDays(30), "1000");
        pending(twentyNine, today.minusDays(29), "1000");
        pending(sixty, today.minusDays(60), "1000");

        assertThat(ids(list("minDays=30"))).containsExactlyInAnyOrder(thirty, sixty);
    }

    @Test
    @DisplayName("Filtrar por estado del socio: activos o dados de baja")
    void filtrarPorEstadoDelSocio() {
        long active = member("Juana", "Peralta", activo, "ACTIVE");
        long gone = member("Néstor", "Cabrera", activo, "INACTIVE");
        pending(active, today.minusDays(30), "1000");
        pending(gone, today.minusDays(30), "1000");

        assertThat(ids(list("memberStatus=ACTIVE"))).containsExactly(active);
        assertThat(ids(list("memberStatus=INACTIVE"))).containsExactly(gone);
        assertThat(ids(list(""))).containsExactlyInAnyOrder(active, gone);
    }

    @Test
    @DisplayName("Filtros combinados: búsqueda, días mínimos y estado a la vez, y los totales responden a ellos")
    void filtrosCombinados() {
        long match = member("Juana", "Peralta", activo, "INACTIVE");
        long tooRecent = member("Ana", "Peralta", activo, "INACTIVE");
        long active = member("Rosa", "Peralta", activo, "ACTIVE");
        long other = member("Néstor", "Cabrera", activo, "INACTIVE");
        pending(match, today.minusDays(60), "7000");
        pending(tooRecent, today.minusDays(20), "1000");
        pending(active, today.minusDays(60), "1000");
        pending(other, today.minusDays(60), "1000");

        String body = list("search=Peralta&minDays=30&memberStatus=INACTIVE");

        assertThat(ids(body)).containsExactly(match);
        assertThat(amount(body, "$.totals.overdueAmount")).isEqualByComparingTo("7000");
    }

    // ------------------------------------------------------------------
    //  Exportación
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Exportar a Excel: los mismos socios, a quién reclamar con teléfono y correo, los filtros y los totales")
    void exportarAExcel() throws IOException {
        long cadet = member("Valentina", "Pereyra", cadete, "ACTIVE");
        long mother = person("Silvia", "Ferreyra", "351 408 6631", "silvia.ferreyra@correo.com");
        pendingTo(cadet, mother, today.minusDays(72), "42000");
        pending(member("Joaquín", "Paz", activo, "ACTIVE"), today.minusDays(65), "22500");
        pending(member("Diego", "Aguirre", activo, "ACTIVE"), today.minusDays(15), "7500");

        HttpResponse<byte[]> file = new Downloader("secretaria@gmail.com").get(URL + "/export?format=xlsx&minDays=30");

        assertThat(file.statusCode()).isEqualTo(200);
        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file.body()))) {
            String text = text(workbook);
            assertThat(text).contains("Pereyra", "Paz", "Ferreyra", "351 408 6631", "silvia.ferreyra@correo.com", "30")
                    .doesNotContain("Aguirre");
            assertThat(numericCellIn(totalRow(workbook)).getNumericCellValue()).isEqualTo(64500.0);
        }
    }

    @Test
    @DisplayName("Exportar a PDF: nombre del club, fecha de emisión, filtros, socios con a quién reclamar y totales")
    void exportarAPdf() throws IOException {
        long cadet = member("Valentina", "Pereyra", cadete, "ACTIVE");
        long mother = person("Silvia", "Ferreyra", "351 408 6631", "silvia.ferreyra@correo.com");
        pendingTo(cadet, mother, today.minusDays(72), "42000");
        pending(member("Joaquín", "Paz", activo, "ACTIVE"), today.minusDays(65), "22500");

        HttpResponse<byte[]> file = new Downloader("secretaria@gmail.com").get(URL + "/export?format=pdf&minDays=30");

        assertThat(file.statusCode()).isEqualTo(200);
        try (PDDocument pdf = Loader.loadPDF(file.body())) {
            String text = new PDFTextStripper().getText(pdf);
            assertThat(text.toLowerCase()).contains("centro blanco y negro");
            assertThat(text).contains(today.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")), "30", "Pereyra", "Paz",
                    "Ferreyra", "351 408 6631", "64.500");
        }
    }

    @Test
    @DisplayName("Importes como números: en el Excel la deuda es un número con separador de miles y dos decimales")
    void importesComoNumeros() throws IOException {
        pending(member("Ramiro", "Ledesma", cadete, "ACTIVE"), today.minusDays(96), "1234567.50");

        HttpResponse<byte[]> file = new Downloader("secretaria@gmail.com").get(URL + "/export?format=xlsx");

        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file.body()))) {
            Cell amountCell = numericCellIn(rowWith(workbook.getSheetAt(0), "Ledesma"));
            assertThat(amountCell.getNumericCellValue()).isEqualTo(1234567.50);
            assertThat(amountCell.getCellStyle().getDataFormatString()).contains("#,##0").contains(".00");
        }
    }

    // ------------------------------------------------------------------
    //  No escribe nada y permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Consultar no modifica: después de listar, ver el detalle y exportar, socios y cargos quedan iguales")
    void consultarNoModifica() {
        long moroso = member("Juana", "Peralta", activo, "ACTIVE");
        pending(moroso, today.minusDays(40), "15000");
        pending(moroso, today.plusDays(10), "9000");
        List<Map<String, Object>> members = jdbc.queryForList("SELECT * FROM members ORDER BY id");
        List<Map<String, Object>> charges = jdbc.queryForList("SELECT * FROM charges ORDER BY id");

        list("");
        staff.get(URL + "/" + moroso);
        new Downloader("secretaria@gmail.com").get(URL + "/export?format=pdf");

        assertThat(jdbc.queryForList("SELECT * FROM members ORDER BY id")).isEqualTo(members);
        assertThat(jdbc.queryForList("SELECT * FROM charges ORDER BY id")).isEqualTo(charges);
    }

    @Test
    @DisplayName("Secretaría, administrador y contador ven, abren el detalle y exportan; portero y cobrador reciben FORBIDDEN")
    void permisos() {
        long moroso = member("Juana", "Peralta", activo, "ACTIVE");
        pending(moroso, today.minusDays(40), "15000");
        for (String role : List.of("ADMIN", "ACCOUNTANT")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Client client = loggedIn(email);
            assertThat(client.get(URL).statusCode()).as(role).isEqualTo(200);
            assertThat(client.get(URL + "/" + moroso).statusCode()).as(role).isEqualTo(200);
            assertThat(new Downloader(email).get(URL + "/export?format=pdf").statusCode()).as(role).isEqualTo(200);
        }
        for (String role : List.of("GATEKEEPER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Client client = loggedIn(email);
            Errors.verify(client.get(URL), 403, "FORBIDDEN");
            Errors.verify(client.get(URL + "/" + moroso), 403, "FORBIDDEN");
            Errors.verify(client.get(URL + "/export?format=pdf"), 403, "FORBIDDEN");
        }
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Filtros inválidos: días negativos, estado, orden o sentido desconocidos, tamaño no admitido o formato desconocido")
    void filtrosInvalidos() {
        Errors.verify(staff.get(URL + "?minDays=-1"), 400, "VALIDATION_ERROR");
        Errors.verify(staff.get(URL + "?memberStatus=PAID"), 400, "VALIDATION_ERROR");
        Errors.verify(staff.get(URL + "?sort=birthDate"), 400, "VALIDATION_ERROR");
        Errors.verify(staff.get(URL + "?sort=name&direction=up"), 400, "VALIDATION_ERROR");
        Errors.verify(staff.get(URL + "?size=10"), 400, "VALIDATION_ERROR");
        Errors.verify(staff.get(URL + "/export?format=docx"), 400, "VALIDATION_ERROR");
    }

    @Test
    @DisplayName("Detalle de un socio que no es moroso o no existe: responde DELINQUENT_NOT_FOUND")
    void detalleDeUnSocioQueNoEsMoroso() {
        long inGrace = member("Juana", "Peralta", activo, "ACTIVE");
        pending(inGrace, today.minusDays(5), "15000");

        Errors.verify(staff.get(URL + "/" + inGrace), 404, "DELINQUENT_NOT_FOUND");
        Errors.verify(staff.get(URL + "/99999"), 404, "DELINQUENT_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: la lista y el detalle responden 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL), 401, "UNAUTHENTICATED");
        Errors.verify(new Client(port).get(URL + "/1"), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas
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

    private static List<Long> ids(String body) {
        return ids(body, "$.items[*].memberId");
    }

    private static List<Long> ids(String body, String path) {
        List<Number> ids = JsonPath.read(body, path);
        return ids.stream().map(Number::longValue).toList();
    }

    /** El ítem de la lista de ese socio, como JSON. */
    private static String item(String body, long memberId) {
        List<Map<String, Object>> found = JsonPath.read(body, "$.items[?(@.memberId == " + memberId + ")]");
        assertThat(found).as("el socio %d en la lista", memberId).hasSize(1);
        return JsonPath.parse(found.get(0)).jsonString();
    }

    private static BigDecimal amount(String body, String path) {
        return new BigDecimal(JsonPath.read(body, path).toString());
    }

    /** El texto de todas las hojas del libro: los filtros y los totales pueden estar en cualquiera. */
    private static String text(Workbook workbook) {
        StringBuilder text = new StringBuilder();
        for (Sheet sheet : workbook) {
            text.append(text(sheet));
        }
        return text.toString();
    }

    /**
     * La fila del total cobrado, en cualquier hoja: una celda de texto que empieza con «Total» y al lado un número.
     * Así no se confunde con el encabezado de la columna «Total».
     */
    private static Row totalRow(Workbook workbook) {
        for (Sheet sheet : workbook) {
            for (Row row : sheet) {
                boolean label = false;
                boolean number = false;
                for (Cell cell : row) {
                    label |= cell.getCellType() == CellType.STRING && cell.getStringCellValue().trim().startsWith("Total");
                    number |= cell.getCellType() == CellType.NUMERIC;
                }
                if (label && number) {
                    return row;
                }
            }
        }
        throw new AssertionError("No hay ninguna fila de total con un importe numérico");
    }

    private static String text(Sheet sheet) {
        StringBuilder text = new StringBuilder();
        for (Row row : sheet) {
            text.append(text(row)).append('\n');
        }
        return text.toString();
    }

    private static String text(Row row) {
        DataFormatter formatter = new DataFormatter();
        StringBuilder text = new StringBuilder();
        for (Cell cell : row) {
            text.append(formatter.formatCellValue(cell)).append(' ');
        }
        return text.toString();
    }

    private static Row rowWith(Sheet sheet, String content) {
        for (Row row : sheet) {
            for (Cell cell : row) {
                if (cell.getCellType() == CellType.STRING && cell.getStringCellValue().contains(content)) {
                    return row;
                }
            }
        }
        throw new AssertionError("No hay ninguna fila con «" + content + "»");
    }

    /** La última celda numérica de la fila: el importe (o el total). */
    private static Cell numericCellIn(Row row) {
        Cell last = null;
        for (Cell cell : row) {
            if (cell.getCellType() == CellType.NUMERIC) {
                last = cell;
            }
        }
        assertThat(last).as("una celda numérica en la fila").isNotNull();
        return last;
    }

    private long person(String firstName, String lastName, String phone, String email) {
        return jdbc.queryForObject("INSERT INTO people (first_name, last_name, phone, email, birth_date) "
                + "VALUES (?, ?, ?, ?, DATE '1980-01-01') RETURNING id", Long.class, firstName, lastName, phone, email);
    }

    private long member(String firstName, String lastName, long category, String status) {
        long person = person(firstName, lastName, null, null);
        return jdbc.queryForObject("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on, "
                + "left_on) VALUES (?, ?, ?, ?::member_status, DATE '2020-01-01', ?) RETURNING id", Long.class, person,
                nextMemberNumber++, category, status, "INACTIVE".equals(status) ? Date.valueOf(today.minusDays(1)) : null);
    }

    private long personOf(long memberId) {
        return jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, memberId);
    }

    /** Un período nuevo con ese vencimiento; el año y el mes no importan para la mora. */
    private long period(LocalDate dueDate) {
        int index = nextPeriod++;
        return jdbc.queryForObject("INSERT INTO billing_periods (year, month, due_date) VALUES (?, ?, ?) RETURNING id",
                Long.class, 2040 + index / 12, index % 12 + 1, Date.valueOf(dueDate));
    }

    /** Un cargo pendiente reclamado al propio socio. */
    private long pending(long memberId, LocalDate dueDate, String amount) {
        return pendingTo(memberId, personOf(memberId), dueDate, amount);
    }

    private long pendingTo(long memberId, long billedTo, LocalDate dueDate, String amount) {
        return charge(memberId, billedTo, dueDate, amount, "PENDING", null, null);
    }

    private void paid(long memberId, LocalDate dueDate) {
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
        charge(memberId, personOf(memberId), dueDate, "15000", "PAID", payment, null);
    }

    private void cancelled(long memberId, LocalDate dueDate) {
        charge(memberId, personOf(memberId), dueDate, "15000", "CANCELLED", null, today.minusDays(1));
    }

    private long charge(long memberId, long billedTo, LocalDate dueDate, String amount, String status, Long paymentId,
                        LocalDate cancelledOn) {
        return jdbc.queryForObject("INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                + "concept_id, description, amount, income_account_id, status, payment_id, cancelled_on, "
                + "cancelled_reason) VALUES (?, ?, ?, 'OTHER', ?, 'Cuota', ?, ?, ?::charge_status, ?, ?, ?) RETURNING id",
                Long.class, period(dueDate), memberId, billedTo, concept, new BigDecimal(amount), incomeAccount, status,
                paymentId, cancelledOn == null ? null : Date.valueOf(cancelledOn), cancelledOn == null ? null : "Error");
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
