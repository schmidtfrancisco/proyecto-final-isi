package ar.org.centroblancoynegro.gestion.evaluacion.us11;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
import java.io.ByteArrayInputStream;
import java.io.IOException;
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
import java.util.ArrayList;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.cos.COSName;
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
 * Tests ocultos de la US-11 · Exportar listado de socios.
 *
 * Son de caja negra: preparan los datos con SQL directo, piden el archivo por
 * HTTP como lo haría el navegador y lo abren con POI (Excel) y PDFBox (PDF).
 * El orden y los socios esperados salen de GET /api/members (US-2) con los
 * mismos filtros: el archivo tiene que coincidir con lo que muestra el listado.
 * Columnas del archivo, en orden: N° de socio, Apellido y nombre, DNI,
 * Categoría, Estado, Fecha de alta, Correo, Teléfono.
 * El aviso de «nada para exportar» y la descarga en el navegador son de la
 * pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-11 · Exportar listado de socios")
class US11ExportarListadoTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private static final String URL = "/api/members/export";

    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private static final int NUMBER = 0;
    private static final int NAME = 1;
    private static final int DNI = 2;
    private static final int CATEGORY = 3;
    private static final int STATUS = 4;
    private static final int JOINED = 5;
    private static final int EMAIL = 6;
    private static final int PHONE = 7;

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada, para las respuestas JSON. */
    Client staff;

    /** La misma sesión, para bajar archivos (bytes, no texto). */
    Downloader files;

    LocalDate today;

    long adult;

    long cadet;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas.
        jdbc.execute("TRUNCATE user_roles, users, people, member_categories RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Centro Blanco y Negro') "
                + "ON CONFLICT (id) DO UPDATE SET club_name = 'Centro Blanco y Negro'");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");
        files = new Downloader("secretaria@gmail.com");
        adult = category("Activo mayor");
        cadet = category("Cadete");
    }

    // ------------------------------------------------------------------
    //  Qué socios y en qué orden
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Respeta los filtros: con búsqueda, categoría, estado y orden, el Excel trae los mismos socios y en el mismo orden que el listado")
    void respetaLosFiltros() throws IOException {
        member(4101, "Juana", "Peralta", "30111222", adult, true, "juana@gmail.com", "2926 401010");
        member(4102, "Pedro", "Pereyra", "30111333", adult, true, null, null);
        member(4103, "Ana", "Perez", "30111444", adult, false, null, null);
        member(4104, "Luis", "Peralta", "30111555", cadet, true, null, null);
        member(4105, "Rosa", "Quiroga", "30111666", adult, true, null, null);
        member(4106, "Marta", "Peña", "30111777", adult, true, null, null);
        String filters = "search=pe&categoryId=" + adult + "&status=ACTIVE&sort=memberNumber&direction=desc";

        List<Integer> expected = JsonPath.read(staff.get("/api/members?" + filters + "&size=100").body(),
                "$.items[*].memberNumber");
        List<List<Object>> rows = excel(filters);

        assertThat(expected).containsExactly(4106, 4102, 4101);
        assertThat(rows.stream().map(r -> ((Number) r.get(NUMBER)).intValue()).toList())
                .containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("Respeta los filtros: las columnas son las del listado más la fecha de alta, el correo y el teléfono")
    void columnasDelArchivo() throws IOException {
        member(4101, "Juana", "Peralta", "30111222", adult, true, "juana@gmail.com", "2926 401010");

        List<List<Object>> rows = excel("");

        assertThat(rows).hasSize(1);
        List<Object> row = rows.get(0);
        assertThat(row).hasSize(8);
        assertThat(((Number) row.get(NUMBER)).intValue()).isEqualTo(4101);
        assertThat(row.get(NAME)).isEqualTo("Peralta, Juana");
        assertThat(row.get(DNI)).isEqualTo("30111222");
        assertThat(row.get(CATEGORY)).isEqualTo("Activo mayor");
        assertThat(row.get(STATUS)).isEqualTo("Activo");
        assertThat(row.get(JOINED)).isEqualTo(LocalDate.of(2020, 3, 1));
        assertThat(row.get(EMAIL)).isEqualTo("juana@gmail.com");
        assertThat(row.get(PHONE)).isEqualTo("2926 401010");
    }

    @Test
    @DisplayName("Todas las páginas: con 30 socios (más que una página de 25) el Excel y el PDF traen los 30")
    void todasLasPaginas() throws IOException {
        for (int i = 1; i <= 30; i++) {
            member(4200 + i, "Socio", "Apellido" + String.format("%02d", i), "3020" + String.format("%04d", i), adult,
                    true, null, null);
        }

        List<List<Object>> rows = excel("");
        String pdf = pdfText("");

        assertThat(rows).hasSize(30);
        for (int i = 1; i <= 30; i++) {
            assertThat(pdf).as("socio %d en el PDF", 4200 + i).contains("Apellido" + String.format("%02d", i));
        }
    }

    @Test
    @DisplayName("Padrón completo: con el estado ALL y sin otros filtros, hay una fila por cada socio, activos y dados de baja")
    void padronCompleto() throws IOException {
        member(4101, "Juana", "Peralta", "30111222", adult, true, null, null);
        member(4102, "Pedro", "Pereyra", "30111333", cadet, true, null, null);
        member(4103, "Ana", "Perez", "30111444", adult, false, null, null);
        member(4104, "Luis", "Medina", "30111555", cadet, false, null, null);

        List<List<Object>> rows = excel("status=ALL");

        assertThat(rows.stream().map(r -> ((Number) r.get(NUMBER)).intValue()).toList())
                .containsExactlyInAnyOrder(4101, 4102, 4103, 4104);
        assertThat(rows.stream().map(r -> r.get(STATUS)).toList()).contains("Activo", "Inactivo");
    }

    // ------------------------------------------------------------------
    //  Excel
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Excel con datos: el número es número, la fecha de alta es fecha, y DNI, correo y teléfono son texto")
    void excelConDatos() throws IOException {
        member(4101, "Juana", "Peralta", "05111222", adult, true, "juana@gmail.com", "2926401010");

        try (Workbook workbook = workbook("")) {
            Row row = workbook.getSheetAt(0).getRow(1);
            assertThat(row.getCell(NUMBER).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(row.getCell(NUMBER).getNumericCellValue()).isEqualTo(4101);
            Cell joined = row.getCell(JOINED);
            assertThat(joined.getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(DateUtil.isCellDateFormatted(joined)).as("la fecha de alta con formato de fecha").isTrue();
            assertThat(joined.getLocalDateTimeCellValue().toLocalDate()).isEqualTo(LocalDate.of(2020, 3, 1));
            for (int column : List.of(DNI, EMAIL, PHONE)) {
                assertThat(row.getCell(column).getCellType()).as("columna %d", column).isEqualTo(CellType.STRING);
            }
            assertThat(row.getCell(DNI).getStringCellValue()).isEqualTo("05111222");
            assertThat(row.getCell(PHONE).getStringCellValue()).isEqualTo("2926401010");
        }
    }

    @Test
    @DisplayName("Datos vacíos: sin correo ni teléfono, esas celdas quedan vacías, sin «null» ni guiones")
    void datosVacios() throws IOException {
        member(4101, "Juana", "Peralta", "30111222", adult, true, null, null);

        List<Object> row = excel("").get(0);
        String pdf = pdfText("");

        assertThat(row.get(EMAIL)).isNull();
        assertThat(row.get(PHONE)).isNull();
        assertThat(pdf.toLowerCase()).doesNotContain("null");
    }

    // ------------------------------------------------------------------
    //  PDF
    // ------------------------------------------------------------------

    @Test
    @DisplayName("PDF legible: lleva el nombre y el logo del club, la fecha de generación, los filtros y las páginas numeradas")
    void pdfLegible() throws IOException {
        long infantil = category("Infantil");
        for (int i = 1; i <= 120; i++) {
            member(4300 + i, "Socio", "Cadete" + String.format("%03d", i), "3030" + String.format("%04d", i), infantil,
                    true, null, null);
        }

        byte[] bytes = files.get(URL + "?format=pdf&categoryId=" + infantil + "&search=cadete0").body();

        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            String text = new PDFTextStripper().getText(pdf);
            // Lo que está antes de la primera fila es el encabezado: ahí van el club, la fecha y los filtros.
            int firstRow = text.indexOf("Cadete001");
            assertThat(firstRow).as("la primera fila del listado").isPositive();
            String header = text.substring(0, firstRow);
            assertThat(header).contains("Centro Blanco y Negro");
            assertThat(header).containsAnyOf(today.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")), today.toString());
            assertThat(header).as("la categoría filtrada").contains("Infantil");
            assertThat(header.toLowerCase()).as("la búsqueda").contains("cadete0");
            assertThat(text).doesNotContain("Cadete100");
            assertThat(hasImage(pdf.getPage(0))).as("el logo en la primera página").isTrue();

            int pages = pdf.getNumberOfPages();
            assertThat(pages).as("99 socios no entran en una página").isGreaterThan(1);
            for (int page = 1; page <= pages; page++) {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String pageText = stripper.getText(pdf);
                assertThat(pageText).as("número de la página %d", page).containsPattern("\\b" + page + "\\b");
                assertThat(pageText).as("total de páginas en la página %d", page).containsPattern("\\b" + pages + "\\b");
            }
        }
    }

    @Test
    @DisplayName("Mismos datos en los dos: el PDF trae los mismos socios y datos que el Excel, con el estado escrito como en pantalla")
    void mismosDatosEnLosDos() throws IOException {
        member(4101, "Juana", "Peralta", "30111222", adult, true, "juana@gmail.com", "2926 401010");
        member(4103, "Ana", "Perez", "30111444", cadet, false, null, null);

        List<List<Object>> rows = excel("status=ALL");
        String pdf = pdfText("status=ALL");
        // El PDF puede mostrar el DNI con puntos, como la pantalla: se compara sin ellos.
        String pdfWithoutDots = pdf.replaceAll("(?<=\\d)\\.(?=\\d)", "");

        assertThat(rows).hasSize(2);
        for (List<Object> row : rows) {
            assertThat(pdf).contains(String.valueOf(((Number) row.get(NUMBER)).intValue()));
            assertThat(pdfWithoutDots).as("DNI").contains((String) row.get(DNI));
            for (int column : List.of(NAME, CATEGORY, STATUS, EMAIL, PHONE)) {
                if (row.get(column) != null) {
                    assertThat(pdf).as("columna %d", column).contains((String) row.get(column));
                }
            }
        }
        assertThat(pdf).contains("Activo", "Inactivo").doesNotContain("ACTIVE", "INACTIVE");
    }

    // ------------------------------------------------------------------
    //  Detalles del archivo
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Acentos y caracteres: tildes y eñes se leen bien en el Excel y en el PDF")
    void acentosYCaracteres() throws IOException {
        member(4101, "José", "Muñoz Pérez", "30111222", adult, true, null, null);

        List<Object> row = excel("").get(0);
        String pdf = pdfText("");

        assertThat(row.get(NAME)).isEqualTo("Muñoz Pérez, José");
        assertThat(pdf).contains("Muñoz Pérez", "José");
    }

    @Test
    @DisplayName("Nombre del archivo: se descarga como socios-AAAA-MM-DD.pdf o .xlsx, con la fecha de hoy y su tipo")
    void nombreDelArchivo() {
        member(4101, "Juana", "Peralta", "30111222", adult, true, null, null);

        HttpResponse<byte[]> pdf = files.get(URL + "?format=pdf");
        HttpResponse<byte[]> xlsx = files.get(URL + "?format=xlsx");

        assertThat(pdf.statusCode()).isEqualTo(200);
        assertThat(pdf.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("application/pdf"));
        assertThat(pdf.headers().firstValue("Content-Disposition"))
                .hasValueSatisfying(v -> assertThat(v).contains("attachment").contains("socios-" + today + ".pdf"));
        assertThat(xlsx.statusCode()).isEqualTo(200);
        assertThat(xlsx.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith(XLSX));
        assertThat(xlsx.headers().firstValue("Content-Disposition"))
                .hasValueSatisfying(v -> assertThat(v).contains("attachment").contains("socios-" + today + ".xlsx"));
    }

    @Test
    @DisplayName("Sin resultados: un filtro sin socios responde NOTHING_TO_EXPORT en los dos formatos, sin archivo")
    void sinResultados() {
        member(4101, "Juana", "Peralta", "30111222", adult, true, null, null);

        for (String format : List.of("pdf", "xlsx")) {
            HttpResponse<String> response = staff.get(URL + "?format=" + format + "&search=zzzz");
            Errors.verify(response, 409, "NOTHING_TO_EXPORT");
            assertThat(response.headers().firstValue("Content-Disposition")).isEmpty();
        }
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede exportar, el administrador sí")
    void soloSecretariaYAdministrador() {
        member(4101, "Juana", "Peralta", "30111222", adult, true, null, null);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");

        Errors.verify(loggedIn("contador@gmail.com").get(URL + "?format=xlsx"), 403, "FORBIDDEN");
        assertThat(new Downloader("admin@gmail.com").get(URL + "?format=xlsx").statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("Formato inválido: sin formato o con uno desconocido responde VALIDATION_ERROR en format")
    void formatoInvalido() {
        member(4101, "Juana", "Peralta", "30111222", adult, true, null, null);

        for (String query : List.of("", "?format=csv")) {
            HttpResponse<String> response = staff.get(URL + query);
            Errors.verify(response, 400, "VALIDATION_ERROR");
            assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).as(query).contains("format");
        }
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(URL + "?format=pdf"), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    /** Las filas de datos del Excel (sin la de encabezados), con cada celda leída según su tipo. */
    private List<List<Object>> excel(String filters) throws IOException {
        try (Workbook workbook = workbook(filters)) {
            Sheet sheet = workbook.getSheetAt(0);
            List<List<Object>> rows = new ArrayList<>();
            for (int r = 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) {
                    continue;
                }
                List<Object> values = new ArrayList<>();
                for (int c = 0; c < 8; c++) {
                    values.add(value(row.getCell(c)));
                }
                rows.add(values);
            }
            assertThat(new DataFormatter().formatCellValue(sheet.getRow(0).getCell(0))).as("fila de encabezados")
                    .isNotBlank();
            return rows;
        }
    }

    private Workbook workbook(String filters) throws IOException {
        HttpResponse<byte[]> response = files.get(URL + "?format=xlsx" + (filters.isEmpty() ? "" : "&" + filters));
        assertThat(response.statusCode()).isEqualTo(200);
        return new XSSFWorkbook(new ByteArrayInputStream(response.body()));
    }

    /** Número como Number, fecha como LocalDate, texto como String; vacía o en blanco, null. */
    private static Object value(Cell cell) {
        if (cell == null || cell.getCellType() == CellType.BLANK) {
            return null;
        }
        if (cell.getCellType() == CellType.NUMERIC) {
            return DateUtil.isCellDateFormatted(cell)
                    ? cell.getLocalDateTimeCellValue().toLocalDate()
                    : (Number) cell.getNumericCellValue();
        }
        String text = new DataFormatter().formatCellValue(cell);
        return text.isBlank() ? null : text;
    }

    private String pdfText(String filters) throws IOException {
        HttpResponse<byte[]> response = files.get(URL + "?format=pdf" + (filters.isEmpty() ? "" : "&" + filters));
        assertThat(response.statusCode()).isEqualTo(200);
        try (PDDocument pdf = Loader.loadPDF(response.body())) {
            return new PDFTextStripper().getText(pdf);
        }
    }

    private static boolean hasImage(PDPage page) throws IOException {
        PDResources resources = page.getResources();
        if (resources == null) {
            return false;
        }
        for (COSName name : resources.getXObjectNames()) {
            if (resources.isImageXObject(name)) {
                return true;
            }
        }
        return false;
    }

    private long category(String name) {
        return jdbc.queryForObject("INSERT INTO member_categories (name, is_active) VALUES (?, true) RETURNING id",
                Long.class, name);
    }

    private void member(int number, String firstName, String lastName, String document, long categoryId,
                        boolean active, String email, String phone) {
        long person = jdbc.queryForObject("INSERT INTO people (first_name, last_name, document_type, document_number, "
                + "birth_date, email, phone) VALUES (?, ?, 'DNI', ?, DATE '1990-01-01', ?, ?) RETURNING id", Long.class,
                firstName, lastName, document, email, phone);
        jdbc.update("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on, left_on) "
                + "VALUES (?, ?, ?, ?::member_status, DATE '2020-03-01', ?)", person, number, categoryId,
                active ? "ACTIVE" : "INACTIVE", active ? null : Date.valueOf(LocalDate.of(2025, 6, 30)));
    }

    /**
     * Baja archivos con su propia sesión: entra por el mismo formulario que el navegador
     * (con el token CSRF de la cookie XSRF-TOKEN) y lee la respuesta como bytes.
     */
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
