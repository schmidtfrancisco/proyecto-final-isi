package ar.org.centroblancoynegro.gestion.evaluacion.us36;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tests ocultos de la US-36 · Administrar los precios de un concepto.
 *
 * Son de caja negra: los conceptos se cargan con SQL directo y los precios se
 * cargan, corrigen y eliminan por HTTP. Un precio «cargado antes de hoy» se
 * prepara con SQL, con created_at de ayer. Las fechas usan el día de hoy del
 * club (America/Argentina/Buenos_Aires).
 * Que la fecha venga propuesta con hoy, que la acción no esté para un concepto
 * inactivo, el botón «Usar» del sugerido y el aviso del importe cero son de la
 * pantalla y van en la lista de verificación.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-36 · Administrar los precios de un concepto")
class US36PreciosDeUnConceptoTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    /** El concepto general (por defecto) de Vóley · Sub-14; Vóley sugiere $15.000. */
    long volleyGeneral;

    /** Un adicional de Vóley · Sub-14 («Matrícula»). */
    long volleyExtra;

    /** El concepto general de Natación · Escuelita; Natación no tiene sugerido. */
    long swimmingGeneral;

    /** El concepto por defecto de la categoría Activo. */
    long categoryGeneral;

    /** Un concepto esporádico («Varios»). */
    long other;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas (grupos, conceptos, precios, cargos).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "disciplines, billing_periods, payment_methods, financial_accounts RESTART IDENTITY CASCADE");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");

        long income = jdbc.queryForObject("INSERT INTO accounts (number_code, name, account_type, is_postable, "
                + "is_active) VALUES ('4.1.1.01.001', 'Cuotas sociales', 'INCOME', true, true) RETURNING id", Long.class);
        long category = jdbc.queryForObject("INSERT INTO member_categories (name, is_active, income_account_id) "
                + "VALUES ('Activo', true, ?) RETURNING id", Long.class, income);
        long volley = jdbc.queryForObject("INSERT INTO disciplines (name, icon, suggested_fee_amount) "
                + "VALUES ('Vóley', 'volleyball', 15000) RETURNING id", Long.class);
        long swimming = jdbc.queryForObject("INSERT INTO disciplines (name, icon) VALUES ('Natación', 'waves') "
                + "RETURNING id", Long.class);
        long sub14 = jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name) VALUES (?, 'Sub-14') "
                + "RETURNING id", Long.class, volley);
        long school = jdbc.queryForObject("INSERT INTO discipline_groups (discipline_id, name) VALUES (?, 'Escuelita') "
                + "RETURNING id", Long.class, swimming);

        volleyGeneral = concept("INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default) "
                + "VALUES ('ACTIVITY', ?, true) RETURNING id", sub14);
        volleyExtra = concept("INSERT INTO billable_concepts (charge_type, discipline_group_id, name) "
                + "VALUES ('ACTIVITY', ?, 'Matrícula') RETURNING id", sub14);
        swimmingGeneral = concept("INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default) "
                + "VALUES ('ACTIVITY', ?, true) RETURNING id", school);
        categoryGeneral = concept("INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                + "VALUES ('MEMBERSHIP', ?, true) RETURNING id", category);
        other = concept("INSERT INTO billable_concepts (charge_type, code, name, income_account_id) "
                + "VALUES ('OTHER', 'VAR', 'Varios', ?) RETURNING id", income);
    }

    // ------------------------------------------------------------------
    //  Cargar un precio
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Alta de un precio: queda registrado con su importe y su fecha, y rige desde esa fecha")
    void altaDeUnPrecio() {
        HttpResponse<String> response = create(volleyGeneral, "15500", today);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        String body = response.body();
        assertThat(amount(body, "$.amount")).isEqualByComparingTo("15500");
        assertThat((String) JsonPath.read(body, "$.validFrom")).isEqualTo(today.toString());
        assertThat((Boolean) JsonPath.read(body, "$.isCurrent")).isTrue();
        assertThat((Boolean) JsonPath.read(body, "$.editable")).isTrue();
        long id = ((Number) JsonPath.read(body, "$.id")).longValue();
        assertThat(jdbc.queryForObject("SELECT amount FROM concept_prices WHERE id = ? AND concept_id = ? AND valid_from = ?",
                BigDecimal.class, id, volleyGeneral, Date.valueOf(today))).isEqualByComparingTo("15500");
        assertThat(JsonPath.<List<Integer>>read(history(volleyGeneral), "$.items[*].id")).containsExactly((int) id);
    }

    @Test
    @DisplayName("Fecha futura: una vigencia posterior a hoy responde VALIDATION_ERROR en validFrom y no guarda nada")
    void fechaFutura() {
        HttpResponse<String> response = create(volleyGeneral, "15500", today.plusDays(1));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(JsonPath.<List<String>>read(response.body(), "$.details.fields")).contains("validFrom");
        assertThat(prices(volleyGeneral)).isZero();
    }

    @Test
    @DisplayName("Vigencia pasada: una vigencia anterior a hoy se acepta y queda como vigente")
    void vigenciaPasada() {
        HttpResponse<String> response = create(volleyGeneral, "14000", today.minusDays(20));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat((String) JsonPath.read(response.body(), "$.validFrom")).isEqualTo(today.minusDays(20).toString());
        assertThat((Boolean) JsonPath.read(response.body(), "$.isCurrent")).isTrue();
        assertThat((Boolean) JsonPath.read(response.body(), "$.editable")).as("se cargó hoy").isTrue();
    }

    @Test
    @DisplayName("Precio sugerido del concepto general: el historial trae el sugerido de la disciplina")
    void precioSugeridoDelConceptoGeneral() {
        String body = history(volleyGeneral);

        assertThat(amount(body, "$.concept.suggestedPrice")).isEqualByComparingTo("15000");
        assertThat(((Number) JsonPath.read(body, "$.concept.id")).longValue()).isEqualTo(volleyGeneral);
        assertThat((Boolean) JsonPath.read(body, "$.concept.isActive")).isTrue();
    }

    @Test
    @DisplayName("Sin sugerido: adicionales, categorías, esporádicos y grupos cuya disciplina no tiene sugerido traen null")
    void sinSugerido() {
        for (long concept : List.of(swimmingGeneral, volleyExtra, categoryGeneral, other)) {
            String body = history(concept);
            assertThat((Object) JsonPath.read(body, "$.concept.suggestedPrice")).as("concepto %d", concept).isNull();
        }
    }

    @Test
    @DisplayName("Dos precios con la misma fecha: responde DUPLICATE_PRICE_DATE con el importe registrado ese día")
    void dosPreciosConLaMismaFecha() {
        LocalDate date = today.minusDays(5);
        oldPrice(volleyGeneral, "12000", date);

        HttpResponse<String> response = create(volleyGeneral, "13000", date);

        Errors.verify(response, 409, "DUPLICATE_PRICE_DATE");
        assertThat(new BigDecimal(JsonPath.read(response.body(), "$.details.amount").toString()))
                .isEqualByComparingTo("12000");
        assertThat(prices(volleyGeneral)).isEqualTo(1);
    }

    @Test
    @DisplayName("Misma fecha en otro concepto: una fecha que ya usa otro concepto se acepta")
    void mismaFechaEnOtroConcepto() {
        LocalDate date = today.minusDays(5);
        oldPrice(volleyExtra, "3000", date);

        HttpResponse<String> response = create(volleyGeneral, "15000", date);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(prices(volleyGeneral)).isEqualTo(1);
        assertThat(prices(volleyExtra)).isEqualTo(1);
    }

    @Test
    @DisplayName("Importe cero: se acepta y queda como vigente")
    void importeCero() {
        HttpResponse<String> response = create(categoryGeneral, "0", today);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(amount(response.body(), "$.amount")).isEqualByComparingTo("0");
        assertThat((Boolean) JsonPath.read(response.body(), "$.isCurrent")).isTrue();
    }

    @Test
    @DisplayName("Importe negativo: responde VALIDATION_ERROR en amount y no guarda nada")
    void importeNegativo() {
        HttpResponse<String> response = create(volleyGeneral, "-1", today);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(JsonPath.<List<String>>read(response.body(), "$.details.fields")).contains("amount");
        assertThat(prices(volleyGeneral)).isZero();
    }

    @Test
    @DisplayName("El precio anterior no se pisa: al cargar uno nuevo, el anterior sigue con su importe y su fecha")
    void elPrecioAnteriorNoSePisa() {
        long previous = oldPrice(volleyGeneral, "12000", LocalDate.of(2026, 1, 1));

        assertThat(create(volleyGeneral, "15000", today).statusCode()).isEqualTo(201);

        String body = history(volleyGeneral);
        assertThat(JsonPath.<List<Integer>>read(body, "$.items[*].id")).hasSize(2).contains((int) previous);
        assertThat(amount(body, "$.items[1].amount")).isEqualByComparingTo("12000");
        assertThat((String) JsonPath.read(body, "$.items[1].validFrom")).isEqualTo("2026-01-01");
        assertThat((Boolean) JsonPath.read(body, "$.items[1].isCurrent")).isFalse();
        assertThat((Boolean) JsonPath.read(body, "$.items[0].isCurrent")).isTrue();
    }

    // ------------------------------------------------------------------
    //  Corregir el precio del día
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Corregir el precio cargado hoy: se guarda con el importe y la fecha nuevos")
    void corregirElPrecioCargadoHoy() {
        long id = created(create(volleyGeneral, "15500", today));

        HttpResponse<String> response = update(volleyGeneral, id, "15800", today.minusDays(3));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(amount(response.body(), "$.amount")).isEqualByComparingTo("15800");
        assertThat((String) JsonPath.read(response.body(), "$.validFrom")).isEqualTo(today.minusDays(3).toString());
        assertThat(jdbc.queryForMap("SELECT amount, valid_from FROM concept_prices WHERE id = ?", id))
                .containsEntry("valid_from", Date.valueOf(today.minusDays(3)));
        assertThat(prices(volleyGeneral)).isEqualTo(1);

        HttpResponse<String> sameDate = update(volleyGeneral, id, "16000", today.minusDays(3));
        assertThat(sameDate.statusCode()).as("su propia fecha no cuenta como repetida").isEqualTo(200);
    }

    @Test
    @DisplayName("Eliminar el precio cargado hoy: desaparece y vuelve a regir el anterior, o queda sin precio")
    void eliminarElPrecioCargadoHoy() {
        long previous = oldPrice(volleyGeneral, "12000", LocalDate.of(2026, 1, 1));
        long id = created(create(volleyGeneral, "15000", today));
        long only = created(create(volleyExtra, "3000", today));

        assertThat(staff.delete(prices(volleyGeneral, id)).statusCode()).isEqualTo(204);
        assertThat(staff.delete(prices(volleyExtra, only)).statusCode()).isEqualTo(204);

        String body = history(volleyGeneral);
        assertThat(JsonPath.<List<Integer>>read(body, "$.items[*].id")).containsExactly((int) previous);
        assertThat((Boolean) JsonPath.read(body, "$.items[0].isCurrent")).isTrue();
        assertThat(JsonPath.<List<Object>>read(history(volleyExtra), "$.items")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM concept_prices WHERE id IN (?, ?)", Integer.class, id, only))
                .as("borrado físico").isZero();
    }

    @Test
    @DisplayName("Un precio de días anteriores no se toca: no es editable, y corregirlo o eliminarlo responde PRICE_NOT_EDITABLE")
    void unPrecioDeDiasAnterioresNoSeToca() {
        long id = oldPrice(volleyGeneral, "12000", today.minusDays(1));

        String body = history(volleyGeneral);
        assertThat((Boolean) JsonPath.read(body, "$.items[0].editable")).isFalse();
        Errors.verify(update(volleyGeneral, id, "13000", today.minusDays(1)), 409, "PRICE_NOT_EDITABLE");
        Errors.verify(staff.delete(prices(volleyGeneral, id)), 409, "PRICE_NOT_EDITABLE");
        assertThat(jdbc.queryForObject("SELECT amount FROM concept_prices WHERE id = ?", BigDecimal.class, id))
                .isEqualByComparingTo("12000");
    }

    @Test
    @DisplayName("Las mismas reglas al corregir: fecha futura, fecha repetida o importe negativo se rechazan")
    void lasMismasReglasAlCorregir() {
        LocalDate taken = today.minusDays(30);
        oldPrice(volleyGeneral, "12000", taken);
        long id = created(create(volleyGeneral, "15000", today));

        HttpResponse<String> future = update(volleyGeneral, id, "15000", today.plusDays(1));
        Errors.verify(future, 400, "VALIDATION_ERROR");
        assertThat(JsonPath.<List<String>>read(future.body(), "$.details.fields")).contains("validFrom");

        HttpResponse<String> repeated = update(volleyGeneral, id, "15000", taken);
        Errors.verify(repeated, 409, "DUPLICATE_PRICE_DATE");
        assertThat(new BigDecimal(JsonPath.read(repeated.body(), "$.details.amount").toString()))
                .isEqualByComparingTo("12000");

        HttpResponse<String> negative = update(volleyGeneral, id, "-5", today);
        Errors.verify(negative, 400, "VALIDATION_ERROR");
        assertThat(JsonPath.<List<String>>read(negative.body(), "$.details.fields")).contains("amount");

        assertThat(jdbc.queryForMap("SELECT amount, valid_from FROM concept_prices WHERE id = ?", id))
                .containsEntry("valid_from", Date.valueOf(today));
    }

    // ------------------------------------------------------------------
    //  Historial
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Ver historial: todos los precios, del más reciente al más antiguo, con el vigente marcado")
    void verHistorial() {
        long first = oldPrice(volleyGeneral, "10000", LocalDate.of(2025, 3, 1));
        long third = oldPrice(volleyGeneral, "14000", LocalDate.of(2026, 3, 1));
        long second = oldPrice(volleyGeneral, "12000", LocalDate.of(2025, 9, 1));
        long ofOther = oldPrice(volleyExtra, "3000", LocalDate.of(2026, 4, 1));

        String body = history(volleyGeneral);

        assertThat(JsonPath.<List<Integer>>read(body, "$.items[*].id")).containsExactly((int) third, (int) second,
                (int) first).doesNotContain((int) ofOther);
        assertThat(JsonPath.<List<String>>read(body, "$.items[*].validFrom"))
                .containsExactly("2026-03-01", "2025-09-01", "2025-03-01");
        assertThat(JsonPath.<List<Boolean>>read(body, "$.items[*].isCurrent")).containsExactly(true, false, false);
        assertThat(amount(body, "$.items[0].amount")).isEqualByComparingTo("14000");
    }

    @Test
    @DisplayName("Sin precios: el historial de un concepto sin precios trae la lista vacía")
    void sinPrecios() {
        HttpResponse<String> response = staff.get(pricesUrl(other));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<List<Object>>read(response.body(), "$.items")).isEmpty();
        assertThat((String) JsonPath.read(response.body(), "$.concept.name")).isEqualTo("Varios");
    }

    // ------------------------------------------------------------------
    //  Validaciones de lo desactivado
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Se valida igual al confirmar: con el concepto desactivado, cargar, corregir o eliminar responde CONCEPT_INACTIVE")
    void seValidaIgualAlConfirmar() {
        long id = created(create(volleyExtra, "3000", today));
        jdbc.update("UPDATE billable_concepts SET is_active = false WHERE id = ?", volleyExtra);

        Errors.verify(create(volleyExtra, "3500", today.minusDays(1)), 409, "CONCEPT_INACTIVE");
        Errors.verify(update(volleyExtra, id, "3500", today), 409, "CONCEPT_INACTIVE");
        Errors.verify(staff.delete(prices(volleyExtra, id)), 409, "CONCEPT_INACTIVE");
        assertThat(prices(volleyExtra)).isEqualTo(1);
        assertThat((Boolean) JsonPath.read(history(volleyExtra), "$.concept.isActive")).isFalse();
    }

    // ------------------------------------------------------------------
    //  Permisos y contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Secretaría y administrador: los dos cargan, corrigen y eliminan; contador, portero y cobrador reciben FORBIDDEN")
    void permisos() {
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client admin = loggedIn("admin@gmail.com");
        long id = created(admin.post(pricesUrl(volleyGeneral), body("15000", today)));
        assertThat(admin.put(prices(volleyGeneral, id), body("15200", today)).statusCode()).isEqualTo(200);
        assertThat(admin.delete(prices(volleyGeneral, id)).statusCode()).isEqualTo(204);
        long mine = created(create(volleyGeneral, "15000", today));

        for (String role : List.of("ACCOUNTANT", "GATEKEEPER", "COLLECTOR")) {
            String email = role.toLowerCase() + "@gmail.com";
            data.createUser(email, PASSWORD_HASH, true, role);
            Client client = loggedIn(email);
            Errors.verify(client.post(pricesUrl(volleyExtra), body("3000", today)), 403, "FORBIDDEN");
            Errors.verify(client.put(prices(volleyGeneral, mine), body("16000", today)), 403, "FORBIDDEN");
            Errors.verify(client.delete(prices(volleyGeneral, mine)), 403, "FORBIDDEN");
        }
        assertThat(prices(volleyExtra)).isZero();
        assertThat(jdbc.queryForObject("SELECT amount FROM concept_prices WHERE id = ?", BigDecimal.class, mine))
                .isEqualByComparingTo("15000");
    }

    @Test
    @DisplayName("Datos faltantes: sin importe ni fecha responde VALIDATION_ERROR en amount y validFrom")
    void datosFaltantes() {
        HttpResponse<String> response = staff.post(pricesUrl(volleyGeneral), "{}");

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat(JsonPath.<List<String>>read(response.body(), "$.details.fields")).contains("amount", "validFrom");
        assertThat(prices(volleyGeneral)).isZero();
    }

    @Test
    @DisplayName("Precio inexistente o de otro concepto: responde 404 PRICE_NOT_FOUND")
    void precioDeOtroConcepto() {
        long id = created(create(volleyGeneral, "15000", today));

        Errors.verify(update(volleyExtra, id, "16000", today), 404, "PRICE_NOT_FOUND");
        Errors.verify(staff.delete(prices(volleyExtra, id)), 404, "PRICE_NOT_FOUND");
        Errors.verify(staff.delete(prices(volleyGeneral, 999999)), 404, "PRICE_NOT_FOUND");
        assertThat(prices(volleyGeneral)).isEqualTo(1);
    }

    @Test
    @DisplayName("Concepto inexistente: responde 404 CONCEPT_NOT_FOUND")
    void conceptoInexistente() {
        Errors.verify(staff.get(pricesUrl(999999)), 404, "CONCEPT_NOT_FOUND");
        Errors.verify(create(999999, "1000", today), 404, "CONCEPT_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get(pricesUrl(volleyGeneral)), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private long concept(String sql, Object arg) {
        return jdbc.queryForObject(sql, Long.class, arg);
    }

    private static String pricesUrl(long conceptId) {
        return "/api/billable-concepts/" + conceptId + "/prices";
    }

    private static String prices(long conceptId, long priceId) {
        return pricesUrl(conceptId) + "/" + priceId;
    }

    private static String body(String amount, LocalDate validFrom) {
        return "{\"amount\": " + amount + ", \"validFrom\": \"" + validFrom + "\"}";
    }

    private HttpResponse<String> create(long conceptId, String amount, LocalDate validFrom) {
        return staff.post(pricesUrl(conceptId), body(amount, validFrom));
    }

    private HttpResponse<String> update(long conceptId, long priceId, String amount, LocalDate validFrom) {
        return staff.put(prices(conceptId, priceId), body(amount, validFrom));
    }

    private String history(long conceptId) {
        HttpResponse<String> response = staff.get(pricesUrl(conceptId));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    private static long created(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return ((Number) JsonPath.read(response.body(), "$.id")).longValue();
    }

    /** Un precio cargado ayer (created_at de ayer), así que ya no se puede corregir ni eliminar. */
    private long oldPrice(long conceptId, String amount, LocalDate validFrom) {
        return jdbc.queryForObject("INSERT INTO concept_prices (concept_id, amount, valid_from, created_at) "
                + "VALUES (?, ?, ?, now() - INTERVAL '1 day') RETURNING id", Long.class, conceptId,
                new BigDecimal(amount), Date.valueOf(validFrom));
    }

    private int prices(long conceptId) {
        return jdbc.queryForObject("SELECT count(*) FROM concept_prices WHERE concept_id = ?", Integer.class, conceptId);
    }

    private static BigDecimal amount(String body, String path) {
        return new BigDecimal(JsonPath.read(body, path).toString());
    }
}
