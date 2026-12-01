package ar.org.centroblancoynegro.gestion.evaluacion.us63;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData;
import com.jayway.jsonpath.JsonPath;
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
 * Tests ocultos de la US-63 · Administrar el plan de cuentas.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Acciones disponibles" y "Confirmación
 * explícita" son de la pantalla y van en la lista de verificación del frontend.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-63 · Administrar el plan de cuentas")
class US63AdministrarPlanDeCuentasTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión ya iniciada. */
    Client accountant;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (categorías, grupos, conceptos, cargos, movimientos, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, billing_periods "
                + "RESTART IDENTITY CASCADE");
        data = new TestData(jdbc);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        accountant = new Client(port);
        assertThat(accountant.login("contador@gmail.com", PASSWORD).statusCode()).isEqualTo(204);
    }

    // ------------------------------------------------------------------
    //  Ver
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Árbol: el listado trae cada cuenta con su madre y todos sus datos")
    void arbol() {
        long parent = createAccount(null, "1.1.1.00.000", null, "Caja y bancos", "ASSET", false, true);
        long child = createAccount(parent, "1.1.1.01.002", "CCH", "Caja chica", "ASSET", true, true);

        HttpResponse<String> response = accountant.get("/api/accounts");

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> p = findInList(response.body(), parent);
        assertThat(p.get("parentId")).isNull();
        assertThat(p.get("numberCode")).isEqualTo("1.1.1.00.000");
        assertThat(p.get("code")).isNull();
        assertThat(p.get("name")).isEqualTo("Caja y bancos");
        assertThat(p.get("accountType")).isEqualTo("ASSET");
        assertThat(p.get("isPostable")).isEqualTo(false);
        assertThat(p.get("isActive")).isEqualTo(true);

        Map<String, Object> c = findInList(response.body(), child);
        assertThat(((Number) c.get("parentId")).longValue()).isEqualTo(parent);
        assertThat(c.get("numberCode")).isEqualTo("1.1.1.01.002");
        assertThat(c.get("code")).isEqualTo("CCH");
        assertThat(c.get("name")).isEqualTo("Caja chica");
        assertThat(c.get("isPostable")).isEqualTo(true);
    }

    @Test
    @DisplayName("Inactivas a la vista: una cuenta inactiva figura en el listado como inactiva")
    void inactivasALaVista() {
        long inactive = createAccount(null, "5.1.1.01.009", null, "Gastos viejos", "EXPENSE", true, false);

        HttpResponse<String> response = accountant.get("/api/accounts");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(findInList(response.body(), inactive).get("isActive")).isEqualTo(false);
    }

    // ------------------------------------------------------------------
    //  Alta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Alta válida: queda creada, activa y debajo de su madre")
    void altaValida() {
        long parent = createAccount(null, "1.1.1.00.000", null, "Caja y bancos", "ASSET", false, true);

        HttpResponse<String> response = accountant.post("/api/accounts", """
                { "parentId": %d, "numberCode": "1.1.1.01.002", "code": "CCH",
                  "name": "Caja chica", "accountType": "ASSET", "isPostable": true }
                """.formatted(parent));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith("/api/accounts/" + id));
        assertThat(((Number) JsonPath.read(response.body(), "$.parentId")).longValue()).isEqualTo(parent);
        assertThat((String) JsonPath.read(response.body(), "$.numberCode")).isEqualTo("1.1.1.01.002");
        assertThat((String) JsonPath.read(response.body(), "$.code")).isEqualTo("CCH");
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Caja chica");
        assertThat((String) JsonPath.read(response.body(), "$.accountType")).isEqualTo("ASSET");
        assertThat((Boolean) JsonPath.read(response.body(), "$.isPostable")).isTrue();
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM accounts WHERE id = ?", id);
        assertThat(((Number) row.get("parent_id")).longValue()).isEqualTo(parent);
        assertThat(row.get("number_code")).isEqualTo("1.1.1.01.002");
        assertThat(row.get("name")).isEqualTo("Caja chica");
        assertThat(row.get("is_active")).isEqualTo(true);
    }

    @Test
    @DisplayName("Cuenta raíz: sin madre queda en el primer nivel")
    void cuentaRaiz() {
        HttpResponse<String> response = accountant.post("/api/accounts", """
                { "parentId": null, "numberCode": "6.0.0.00.000", "code": null,
                  "name": "Cuentas de orden", "accountType": null, "isPostable": false }
                """);

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM accounts WHERE id = ?", id);
        assertThat(row.get("parent_id")).isNull();
        assertThat(row.get("account_type")).isNull();
        assertThat(row.get("is_active")).isEqualTo(true);
    }

    @Test
    @DisplayName("Número repetido: se rechaza aunque lo tenga una cuenta inactiva, y se informa cuál")
    void numeroRepetido() {
        long existing = createAccount(null, "1.1.1.01.002", "CCH", "Caja chica", "ASSET", true, false);

        HttpResponse<String> response = accountant.post("/api/accounts", """
                { "parentId": null, "numberCode": "1.1.1.01.002", "code": "OTRA",
                  "name": "Otra caja", "accountType": "ASSET", "isPostable": true }
                """);

        Errors.verify(response, 409, "DUPLICATE_NUMBER_CODE");
        verifyReportedAccount(response.body(), existing, "1.1.1.01.002", "Caja chica");
        assertThat(accountCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Código repetido: se rechaza aunque lo tenga una cuenta inactiva, y se informa cuál")
    void codigoRepetido() {
        long existing = createAccount(null, "1.1.1.01.002", "CCH", "Caja chica", "ASSET", true, false);

        HttpResponse<String> response = accountant.post("/api/accounts", """
                { "parentId": null, "numberCode": "1.1.1.01.009", "code": "CCH",
                  "name": "Otra caja", "accountType": "ASSET", "isPostable": true }
                """);

        Errors.verify(response, 409, "DUPLICATE_CODE");
        verifyReportedAccount(response.body(), existing, "1.1.1.01.002", "Caja chica");
        assertThat(accountCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Datos obligatorios: sin número ni nombre se rechaza y se señalan los dos campos")
    void datosObligatorios() {
        HttpResponse<String> response = accountant.post("/api/accounts", """
                { "parentId": null, "numberCode": "   ", "code": null,
                  "name": null, "accountType": null, "isPostable": true }
                """);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).containsExactlyInAnyOrder("numberCode", "name");
        assertThat(accountCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Editar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Renombrar: queda con el nombre nuevo y el resto no cambia")
    void renombrar() {
        long id = createAccount(null, "1.1.1.01.002", "CCH", "Caja chca", "ASSET", true, true);

        HttpResponse<String> response = accountant.put("/api/accounts/" + id, """
                { "name": "Caja chica", "accountType": "ASSET", "isPostable": true }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Caja chica");
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM accounts WHERE id = ?", id);
        assertThat(row.get("name")).isEqualTo("Caja chica");
        assertThat(row.get("number_code")).isEqualTo("1.1.1.01.002");
        assertThat(row.get("code")).isEqualTo("CCH");
        assertThat(row.get("is_postable")).isEqualTo(true);
        assertThat(typeInDatabase(id)).isEqualTo("ASSET");
    }

    @Test
    @DisplayName("Cambiar si es imputable: queda con el valor nuevo")
    void cambiarSiEsImputable() {
        long id = createAccount(null, "1.1.1.00.000", null, "Caja y bancos", "ASSET", true, true);

        HttpResponse<String> response = accountant.put("/api/accounts/" + id, """
                { "name": "Caja y bancos", "accountType": "ASSET", "isPostable": false }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(response.body(), "$.isPostable")).isFalse();
        assertThat(jdbc.queryForObject("SELECT is_postable FROM accounts WHERE id = ?",
                Boolean.class, id)).isFalse();
    }

    @Test
    @DisplayName("Cambiar el tipo: queda con el tipo nuevo")
    void cambiarElTipo() {
        long id = createAccount(null, "4.1.1.01.001", null, "Cuotas sociales", "EXPENSE", true, true);

        HttpResponse<String> response = accountant.put("/api/accounts/" + id, """
                { "name": "Cuotas sociales", "accountType": "INCOME", "isPostable": true }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.accountType")).isEqualTo("INCOME");
        assertThat(typeInDatabase(id)).isEqualTo("INCOME");
    }

    @Test
    @DisplayName("Cambiar el tipo: dejarlo vacío lo deja sin tipo")
    void dejarElTipoVacio() {
        long id = createAccount(null, "4.0.0.00.000", null, "Recursos y gastos", "INCOME", false, true);

        HttpResponse<String> response = accountant.put("/api/accounts/" + id, """
                { "name": "Recursos y gastos", "accountType": null, "isPostable": false }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> body = JsonPath.read(response.body(), "$");
        assertThat(body.get("accountType")).isNull();
        assertThat(typeInDatabase(id)).isNull();
    }

    // ------------------------------------------------------------------
    //  Desactivar y reactivar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Desactivar: queda inactiva")
    void desactivar() {
        long id = createAccount(null, "5.1.1.01.009", null, "Gastos varios", "EXPENSE", true, true);

        HttpResponse<String> response = accountant.post("/api/accounts/" + id + "/deactivate");

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(isActive(id)).isFalse();
    }

    @Test
    @DisplayName("Reactivar: vuelve a quedar activa")
    void reactivar() {
        long id = createAccount(null, "5.1.1.01.009", null, "Gastos varios", "EXPENSE", true, false);

        HttpResponse<String> response = accountant.post("/api/accounts/" + id + "/reactivate");

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(isActive(id)).isTrue();
    }

    // ------------------------------------------------------------------
    //  Eliminar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Eliminar una cuenta sin uso: deja de existir y su madre queda")
    void eliminarCuentaSinUso() {
        long parent = createAccount(null, "1.1.1.00.000", null, "Caja y bancos", "ASSET", false, true);
        long child = createAccount(parent, "1.1.1.01.002", null, "Caja chica", "ASSET", true, true);

        HttpResponse<String> response = accountant.delete("/api/accounts/" + child);

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(exists(child)).isFalse();
        assertThat(exists(parent)).isTrue();
    }

    @Test
    @DisplayName("Con hijas: no se elimina aunque la hija esté inactiva")
    void conHijas() {
        long parent = createAccount(null, "1.1.1.00.000", null, "Caja y bancos", "ASSET", false, true);
        createAccount(parent, "1.1.1.01.002", null, "Caja chica", "ASSET", true, false);

        HttpResponse<String> response = accountant.delete("/api/accounts/" + parent);

        Errors.verify(response, 409, "ACCOUNT_HAS_CHILDREN");
        assertThat(exists(parent)).isTrue();
    }

    @Test
    @DisplayName("Con movimientos: no se elimina una cuenta con un cargo imputado")
    void conCargo() {
        long id = createAccount(null, "4.1.1.01.001", null, "Cuotas sociales", "INCOME", true, true);
        createChargeFor(id);

        HttpResponse<String> response = accountant.delete("/api/accounts/" + id);

        Errors.verify(response, 409, "ACCOUNT_HAS_MOVEMENTS");
        assertThat(exists(id)).isTrue();
    }

    @Test
    @DisplayName("Con movimientos: no se elimina una cuenta con un gasto o ingreso imputado")
    void conGastoOIngreso() {
        long id = createAccount(null, "5.1.1.01.003", null, "Gas", "EXPENSE", true, true);
        createExpenseFor(id);

        HttpResponse<String> response = accountant.delete("/api/accounts/" + id);

        Errors.verify(response, 409, "ACCOUNT_HAS_MOVEMENTS");
        assertThat(exists(id)).isTrue();
    }

    @ParameterizedTest(name = "Usada en la configuración: asignada a {0}")
    @ValueSource(strings = {"BILLABLE_CONCEPT", "MEMBER_CATEGORY", "DISCIPLINE",
            "DISCIPLINE_GROUP", "FINANCIAL_ACCOUNT", "PAYMENT_METHOD"})
    void usadaEnLaConfiguracion(String place) {
        long id = createAccount(null, "4.1.1.01.001", null, "Cuenta asignada", "INCOME", true, true);
        assignTo(place, id);

        HttpResponse<String> response = accountant.delete("/api/accounts/" + id);

        Errors.verify(response, 409, "ACCOUNT_IN_USE");
        List<String> usedIn = JsonPath.read(response.body(), "$.details.usedIn");
        assertThat(usedIn).containsExactly(place);
        assertThat(exists(id)).isTrue();
    }

    // ------------------------------------------------------------------
    //  Lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Imputable con movimientos: pasarla a no imputable no mueve sus cargos")
    void imputableConMovimientos() {
        long id = createAccount(null, "4.1.1.01.001", null, "Cuotas sociales", "INCOME", true, true);
        long charge = createChargeFor(id);

        HttpResponse<String> response = accountant.put("/api/accounts/" + id, """
                { "name": "Cuotas sociales", "accountType": "INCOME", "isPostable": false }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT income_account_id FROM charges WHERE id = ?",
                Long.class, charge)).isEqualTo(id);
    }

    @Test
    @DisplayName("Desactivar no desasigna: el grupo sigue teniendo la cuenta")
    void desactivarNoDesasigna() {
        long id = createAccount(null, "4.1.2.01.001", null, "Fútbol", "INCOME", true, true);
        long group = assignTo("DISCIPLINE_GROUP", id);

        HttpResponse<String> response = accountant.post("/api/accounts/" + id + "/deactivate");

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(jdbc.queryForObject(
                "SELECT income_account_id FROM discipline_groups WHERE id = ?",
                Long.class, group)).isEqualTo(id);
    }

    @Test
    @DisplayName("Tipo con movimientos: cambiar el tipo no mueve sus gastos o ingresos")
    void tipoConMovimientos() {
        long id = createAccount(null, "5.1.1.01.003", null, "Gas", "EXPENSE", true, true);
        long expense = createExpenseFor(id);

        HttpResponse<String> response = accountant.put("/api/accounts/" + id, """
                { "name": "Gas", "accountType": "INCOME", "isPostable": true }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject(
                "SELECT result_account_id FROM cash_transactions WHERE id = ?",
                Long.class, expense)).isEqualTo(id);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sin sesión: el listado responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Client anonymous = new Client(port);

        HttpResponse<String> response = anonymous.get("/api/accounts");

        Errors.verify(response, 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (datos con SQL directo)
    // ------------------------------------------------------------------

    /** Crea una cuenta del plan y devuelve su id. type puede ser null. */
    private long createAccount(Long parentId, String numberCode, String code, String name,
            String type, boolean postable, boolean active) {
        String typeSql = type == null ? "NULL" : "CAST(? AS account_type)";
        String sql = "INSERT INTO accounts (parent_id, number_code, code, name, account_type, "
                + "is_postable, is_active) VALUES (?, ?, ?, ?, " + typeSql + ", ?, ?) RETURNING id";
        Object[] values = type == null
                ? new Object[] {parentId, numberCode, code, name, postable, active}
                : new Object[] {parentId, numberCode, code, name, type, postable, active};
        return jdbc.queryForObject(sql, Long.class, values);
    }

    /** Crea un cargo de cuota social imputado a la cuenta. Devuelve el id del cargo. */
    private long createChargeFor(long accountId) {
        Long category = jdbc.queryForObject(
                "INSERT INTO member_categories (name) VALUES ('Activo') RETURNING id", Long.class);
        Long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name) VALUES ('Juan', 'Gómez') RETURNING id",
                Long.class);
        Long member = jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, '100', ?, 'ACTIVE', DATE '2026-01-01') RETURNING id",
                Long.class, person, category);
        Long concept = jdbc.queryForObject(
                "INSERT INTO billable_concepts (charge_type, member_category_id, is_default) "
                        + "VALUES ('MEMBERSHIP', ?, true) RETURNING id",
                Long.class, category);
        Long period = jdbc.queryForObject(
                "INSERT INTO billing_periods (year, month, due_date) "
                        + "VALUES (2026, 3, DATE '2026-03-10') RETURNING id",
                Long.class);
        return jdbc.queryForObject(
                "INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                        + "concept_id, description, amount, income_account_id) "
                        + "VALUES (?, ?, ?, 'MEMBERSHIP', ?, 'Activo - Marzo 2026', 15000, ?) RETURNING id",
                Long.class, period, member, person, concept, accountId);
    }

    /** Crea un gasto (cash_transactions) imputado a la cuenta. Devuelve el id del gasto. */
    private long createExpenseFor(long accountId) {
        long cashAccount = createAccount(null, "1.1.1.01.001", null, "Caja", "ASSET", true, true);
        Long financialAccount = jdbc.queryForObject(
                "INSERT INTO financial_accounts (name, account_type, account_id) "
                        + "VALUES ('Caja sede', 'CASH', ?) RETURNING id",
                Long.class, cashAccount);
        Long paymentMethod = jdbc.queryForObject(
                "INSERT INTO payment_methods (name) VALUES ('Efectivo') RETURNING id", Long.class);
        return jdbc.queryForObject(
                "INSERT INTO cash_transactions (direction, result_account_id, financial_account_id, "
                        + "payment_method_id, transaction_date, description, total_amount) "
                        + "VALUES ('EXPENSE', ?, ?, ?, DATE '2026-03-05', 'Gas de la sede', 8000) "
                        + "RETURNING id",
                Long.class, accountId, financialAccount, paymentMethod);
    }

    /** Asigna la cuenta en un lugar de la configuración. Devuelve el id de lo creado. */
    private long assignTo(String place, long accountId) {
        return switch (place) {
            case "BILLABLE_CONCEPT" -> jdbc.queryForObject(
                    "INSERT INTO billable_concepts (code, name, charge_type, income_account_id) "
                            + "VALUES ('INSC', 'Inscripción', 'OTHER', ?) RETURNING id",
                    Long.class, accountId);
            case "MEMBER_CATEGORY" -> jdbc.queryForObject(
                    "INSERT INTO member_categories (name, income_account_id) "
                            + "VALUES ('Activo', ?) RETURNING id",
                    Long.class, accountId);
            case "DISCIPLINE" -> jdbc.queryForObject(
                    "INSERT INTO disciplines (name, default_income_account_id) "
                            + "VALUES ('Fútbol', ?) RETURNING id",
                    Long.class, accountId);
            case "DISCIPLINE_GROUP" -> {
                Long discipline = jdbc.queryForObject(
                        "INSERT INTO disciplines (name) VALUES ('Fútbol') RETURNING id", Long.class);
                yield jdbc.queryForObject(
                        "INSERT INTO discipline_groups (discipline_id, name, income_account_id) "
                                + "VALUES (?, 'Fútbol menores', ?) RETURNING id",
                        Long.class, discipline, accountId);
            }
            case "FINANCIAL_ACCOUNT" -> jdbc.queryForObject(
                    "INSERT INTO financial_accounts (name, account_type, account_id) "
                            + "VALUES ('Caja sede', 'CASH', ?) RETURNING id",
                    Long.class, accountId);
            case "PAYMENT_METHOD" -> jdbc.queryForObject(
                    "INSERT INTO payment_methods (name, has_fee, fee_percentage, fee_expense_account_id) "
                            + "VALUES ('Tarjeta de crédito', true, 3.5, ?) RETURNING id",
                    Long.class, accountId);
            default -> throw new IllegalArgumentException("Lugar desconocido: " + place);
        };
    }

    /** Busca una cuenta por id en la respuesta del listado. */
    private Map<String, Object> findInList(String body, long id) {
        List<Map<String, Object>> found = JsonPath.read(body, "$[?(@.id == " + id + ")]");
        assertThat(found).as("la cuenta %d en el listado", id).hasSize(1);
        return found.get(0);
    }

    private void verifyReportedAccount(String body, long id, String numberCode, String name) {
        assertThat(((Number) JsonPath.read(body, "$.details.account.id")).longValue()).isEqualTo(id);
        assertThat((String) JsonPath.read(body, "$.details.account.numberCode")).isEqualTo(numberCode);
        assertThat((String) JsonPath.read(body, "$.details.account.name")).isEqualTo(name);
    }

    private int accountCount() {
        return jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class);
    }

    private boolean exists(long id) {
        return jdbc.queryForObject("SELECT count(*) FROM accounts WHERE id = ?", Integer.class, id) == 1;
    }

    private boolean isActive(long id) {
        return jdbc.queryForObject("SELECT is_active FROM accounts WHERE id = ?", Boolean.class, id);
    }

    private String typeInDatabase(long id) {
        return jdbc.queryForObject("SELECT account_type::text FROM accounts WHERE id = ?",
                String.class, id);
    }
}
