package ar.org.centroblancoynegro.gestion.evaluacion.us19;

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
import org.junit.jupiter.api.AfterEach;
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
 * Tests ocultos de la US-19 · Administrar los grupos de una disciplina.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Solo disciplinas activas", "Sugerencia de
 * cuenta", "Solo cuentas de ingreso que admitan imputación", "Los doce meses
 * vienen propuestos", "Sugerencia de precio" y "No puedo dejar la disciplina
 * sin seleccionar" son de la pantalla y van en la lista de verificación del
 * frontend.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-19 · Administrar los grupos de una disciplina")
class US19AdministrarGruposTest {

    private static final ZoneId CLUB_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    /** Restricciones temporales para que falle una parte del alta (tests de atomicidad). */
    private static final String BLOCK_CONCEPT = "evaluacion_bloquea_medio_mes";
    private static final String BLOCK_MONTHS = "evaluacion_bloquea_meses";

    private static final String ALL_MONTHS = "[1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12]";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    TestData data;

    /** Un navegador con la sesión de la secretaría ya iniciada. */
    Client staff;

    LocalDate today;

    /** Cuenta del plan de ingreso, imputable y activa. */
    long incomeAccount;

    /** Vóley: activa, con cuenta y precio sugeridos. */
    long voley;

    /** La categoría configurada como socio pleno. */
    long fullMemberCategory;

    @BeforeEach
    void setUpDatabase() {
        dropBlockingConstraints();
        // CASCADE vacía también todo lo que apunta a estas tablas
        // (grupos, meses, conceptos, precios, socios, inscripciones, cargos, configuración, etc.).
        jdbc.execute("TRUNCATE user_roles, users, people, accounts, member_categories, billable_concepts, "
                + "disciplines, billing_periods RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO club_settings (id, club_name) VALUES (1, 'Club de prueba') "
                + "ON CONFLICT (id) DO UPDATE SET special_price_default_category = NULL, "
                + "enrollment_concept_id = NULL");
        today = LocalDate.now(CLUB_ZONE);
        data = new TestData(jdbc);
        data.createUser("secretaria@gmail.com", PASSWORD_HASH, true, "STAFF");
        staff = loggedIn("secretaria@gmail.com");

        incomeAccount = createPlanAccount("4.1.2.07.001", "Vóley femenino", "INCOME", true, true);
        voley = createDiscipline("Vóley", true, incomeAccount, "9000");
        fullMemberCategory = jdbc.queryForObject(
                "INSERT INTO member_categories (name, is_active) VALUES ('Activo pleno', true) RETURNING id",
                Long.class);
        jdbc.update("UPDATE club_settings SET special_price_default_category = ? WHERE id = 1",
                fullMemberCategory);
    }

    @AfterEach
    void dropBlockingConstraints() {
        jdbc.execute("ALTER TABLE billable_concepts DROP CONSTRAINT IF EXISTS " + BLOCK_CONCEPT);
        jdbc.execute("ALTER TABLE group_billing_months DROP CONSTRAINT IF EXISTS " + BLOCK_MONTHS);
    }

    // ------------------------------------------------------------------
    //  Crear grupo de disciplina
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Alta de un grupo: con todos los datos queda creado y activo dentro de la disciplina")
    void altaDeUnGrupo() {
        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14 femenino", 12, 14, "FEMALE", 16, incomeAccount, 9000,
                        "[3, 4, 5, 6, 7, 8, 9, 10, 11, 12]"));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith("/api/discipline-groups/" + id));
        assertThat(((Number) JsonPath.read(response.body(), "$.discipline.id")).longValue()).isEqualTo(voley);
        assertThat((String) JsonPath.read(response.body(), "$.name")).isEqualTo("Sub-14 femenino");
        assertThat((Boolean) JsonPath.read(response.body(), "$.isActive")).isTrue();
        assertThat((List<Integer>) JsonPath.read(response.body(), "$.billingMonths"))
                .containsExactlyInAnyOrder(3, 4, 5, 6, 7, 8, 9, 10, 11, 12);

        Map<String, Object> row = groupRow(id);
        assertThat(((Number) row.get("discipline_id")).longValue()).isEqualTo(voley);
        assertThat(row.get("name")).isEqualTo("Sub-14 femenino");
        assertThat(((Number) row.get("min_age")).intValue()).isEqualTo(12);
        assertThat(((Number) row.get("max_age")).intValue()).isEqualTo(14);
        assertThat(row.get("gender").toString()).isEqualTo("FEMALE");
        assertThat(((Number) row.get("capacity")).intValue()).isEqualTo(16);
        assertThat(((Number) row.get("income_account_id")).longValue()).isEqualTo(incomeAccount);
        assertThat(row.get("is_active")).isEqualTo(true);
        assertThat(billingMonths(id)).containsExactly(3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
    }

    @Test
    @DisplayName("La disciplina se valida igual al confirmar: con la disciplina desactivada se rechaza")
    void disciplinaDesactivada() {
        long hockey = createDiscipline("Hockey", false, null, null);

        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(hockey, "Damas", null, null, null, null, null, null, ALL_MONTHS));

        Errors.verify(response, 409, "DISCIPLINE_INACTIVE");
        assertThat(groupCount()).isZero();
    }

    @Test
    @DisplayName("Nombre repetido en la misma disciplina: se rechaza y se señala el nombre")
    void nombreRepetido() {
        createGroup(voley, "Sub-14", null, incomeAccount);

        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, null, ALL_MONTHS));

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("name");
        assertThat(groupCount()).isEqualTo(1);
    }

    @ParameterizedTest(name = "Datos obligatorios: sin {0} se rechaza y se señala el campo")
    @ValueSource(strings = {"name", "disciplineId"})
    void datosObligatorios(String missing) {
        HttpResponse<String> response = staff.post("/api/discipline-groups", createRequest(
                missing.equals("disciplineId") ? null : voley,
                missing.equals("name") ? "   " : "Sub-14",
                null, null, null, null, null, null, ALL_MONTHS));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly(missing);
        assertThat(groupCount()).isZero();
    }

    @Test
    @DisplayName("Mismo nombre en otra disciplina: se acepta")
    void mismoNombreEnOtraDisciplina() {
        long hockey = createDiscipline("Hockey", true, null, null);
        createGroup(voley, "Sub-14", null, incomeAccount);

        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(hockey, "Sub-14", null, null, null, null, null, null, ALL_MONTHS));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(groupCount()).isEqualTo(2);
    }

    @ParameterizedTest(name = "La cuenta se valida igual al confirmar: al crear, {0}")
    @ValueSource(strings = {"INACTIVE", "NOT_POSTABLE", "NOT_INCOME"})
    void cuentaInvalidaAlCrear(String reason) {
        long account = switch (reason) {
            case "INACTIVE" -> createPlanAccount("4.1.2.07.009", "Vóley viejo", "INCOME", true, false);
            case "NOT_POSTABLE" -> createPlanAccount("4.1.2.07.000", "Otras actividades", "INCOME", false, true);
            default -> createPlanAccount("4.2.1.01.001", "Comisiones", "EXPENSE", true, true);
        };

        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, account, null, ALL_MONTHS));

        Errors.verify(response, 409, "INVALID_ACCOUNT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo(reason);
        assertThat(groupCount()).isZero();
    }

    @Test
    @DisplayName("Grupo sin cuenta: se crea igual, aunque la disciplina tenga cuenta sugerida")
    void grupoSinCuenta() {
        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Mayores", null, null, null, null, null, null, ALL_MONTHS));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(groupRow(id).get("income_account_id")).isNull();
        assertThat((Object) JsonPath.read(response.body(), "$.incomeAccount")).isNull();
    }

    @Test
    @DisplayName("Meses de cobro obligatorios: sin ningún mes se rechaza y se señala el campo")
    void mesesObligatorios() {
        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, null, "[]"));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields"))
                .containsExactly("billingMonths");
        assertThat(groupCount()).isZero();
    }

    @ParameterizedTest(name = "Meses de cobro obligatorios: {0} no es una lista válida de meses")
    @ValueSource(strings = {"[0, 1]", "[12, 13]", "[3, 3]"})
    void mesesInvalidos(String months) {
        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, null, months));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields"))
                .containsExactly("billingMonths");
        assertThat(groupCount()).isZero();
    }

    @Test
    @DisplayName("Los datos orientativos son opcionales: sin rango, género ni cupo se crea igual")
    void datosOrientativosOpcionales() {
        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Recreativo", null, null, null, null, null, null, ALL_MONTHS));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        Map<String, Object> row = groupRow(id);
        assertThat(row.get("min_age")).isNull();
        assertThat(row.get("max_age")).isNull();
        assertThat(row.get("gender")).isNull();
        assertThat(row.get("capacity")).isNull();
    }

    @Test
    @DisplayName("Rango de edad invertido: al crear se rechaza")
    void rangoInvertido() {
        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", 14, 12, null, null, null, null, ALL_MONTHS));

        Errors.verify(response, 400, "INVALID_AGE_RANGE");
        assertThat(groupCount()).isZero();
    }

    @ParameterizedTest(name = "Cupo no positivo: con cupo {0} se rechaza y se señala el campo")
    @ValueSource(ints = {0, -5})
    void cupoNoPositivo(int capacity) {
        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, capacity, null, null, ALL_MONTHS));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("capacity");
        assertThat(groupCount()).isZero();
    }

    @Test
    @DisplayName("Atomicidad: si falla la creación de un concepto, no queda el grupo ni sus meses")
    void atomicidadConceptos() {
        // Hace que la base rechace la media cuota. NOT VALID: no revisa las filas existentes.
        jdbc.execute("ALTER TABLE billable_concepts ADD CONSTRAINT " + BLOCK_CONCEPT
                + " CHECK (name IS DISTINCT FROM 'Medio mes') NOT VALID");

        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, incomeAccount, 9000, ALL_MONTHS));

        assertThat(response.statusCode()).as("el alta no puede responder bien").isGreaterThanOrEqualTo(400);
        assertThat(groupCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM group_billing_months", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM billable_concepts", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM concept_prices", Integer.class)).isZero();
    }

    @Test
    @DisplayName("Atomicidad: si falla la carga de los meses, no queda el grupo ni sus conceptos")
    void atomicidadMeses() {
        jdbc.execute("ALTER TABLE group_billing_months ADD CONSTRAINT " + BLOCK_MONTHS
                + " CHECK (false) NOT VALID");

        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, incomeAccount, 9000, ALL_MONTHS));

        assertThat(response.statusCode()).as("el alta no puede responder bien").isGreaterThanOrEqualTo(400);
        assertThat(groupCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM billable_concepts", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM concept_prices", Integer.class)).isZero();
    }

    // ------------------------------------------------------------------
    //  Conceptos y precios
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Precio negativo: se rechaza y se señala el campo")
    void precioNegativo() {
        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, -100, ALL_MONTHS));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("price");
        assertThat(groupCount()).isZero();
    }

    @Test
    @DisplayName("Se crean los tres conceptos: activos, y el general con el precio vigente desde hoy")
    void seCreanLosTresConceptos() {
        long id = createdId(staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, incomeAccount, 12000, ALL_MONTHS)));

        List<Map<String, Object>> concepts = conceptsOf(id);
        assertThat(concepts).hasSize(3);
        assertThat(concepts).allSatisfy(c -> {
            assertThat(c.get("charge_type").toString()).isEqualTo("ACTIVITY");
            assertThat(c.get("is_active")).isEqualTo(true);
        });

        long general = conceptIdNamed(id, null);
        List<Map<String, Object>> prices = pricesOf(general);
        assertThat(prices).hasSize(1);
        assertThat(decimal(prices.get(0).get("amount"))).isEqualByComparingTo("12000");
        assertThat(prices.get(0).get("valid_from").toString()).isEqualTo(today.toString());
        assertThat(pricesOf(conceptIdNamed(id, "Socio pleno"))).isEmpty();
        assertThat(pricesOf(conceptIdNamed(id, "Medio mes"))).isEmpty();
    }

    @Test
    @DisplayName("Se crean los tres conceptos: sin precio cargado, ninguno tiene precio")
    void seCreanSinPrecio() {
        long id = createdId(staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, null, ALL_MONTHS)));

        assertThat(conceptsOf(id)).hasSize(3);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM concept_prices cp JOIN billable_concepts bc ON bc.id = cp.concept_id "
                        + "WHERE bc.discipline_group_id = ?", Integer.class, id)).isZero();
    }

    @Test
    @DisplayName("Se crean los tres conceptos: el precio 0 se guarda (grupo sin arancel)")
    void seCreanConPrecioCero() {
        long id = createdId(staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, 0, ALL_MONTHS)));

        List<Map<String, Object>> prices = pricesOf(conceptIdNamed(id, null));
        assertThat(prices).hasSize(1);
        assertThat(decimal(prices.get(0).get("amount"))).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("El general es el por defecto: solo el concepto general queda marcado por defecto")
    void elGeneralEsElPorDefecto() {
        long id = createdId(staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, null, ALL_MONTHS)));

        List<Map<String, Object>> defaults = jdbc.queryForList(
                "SELECT name FROM billable_concepts WHERE discipline_group_id = ? AND is_default", id);
        assertThat(defaults).hasSize(1);
        assertThat(defaults.get(0).get("name")).isNull();
    }

    @Test
    @DisplayName("Agregados de los conceptos: el general sin agregado, los otros «Socio pleno» y «Medio mes»")
    void agregadosDeLosConceptos() {
        long id = createdId(staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, null, ALL_MONTHS)));

        List<String> names = jdbc.queryForList(
                "SELECT coalesce(name, '(sin agregado)') FROM billable_concepts WHERE discipline_group_id = ?",
                String.class, id);
        assertThat(names).containsExactlyInAnyOrder("(sin agregado)", "Socio pleno", "Medio mes");
    }

    @Test
    @DisplayName("La tarifa de pleno usa la categoría configurada; los otros dos no llevan categoría")
    void tarifaDePlenoUsaLaCategoria() {
        long id = createdId(staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, null, ALL_MONTHS)));

        assertThat(categoryOfConcept(conceptIdNamed(id, "Socio pleno"))).isEqualTo(fullMemberCategory);
        assertThat(categoryOfConcept(conceptIdNamed(id, null))).isNull();
        assertThat(categoryOfConcept(conceptIdNamed(id, "Medio mes"))).isNull();
    }

    @Test
    @DisplayName("Sin categoría de pleno configurada: se rechaza e informa qué falta")
    void sinCategoriaDePleno() {
        jdbc.update("UPDATE club_settings SET special_price_default_category = NULL WHERE id = 1");

        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, null, ALL_MONTHS));

        Errors.verify(response, 409, "FULL_MEMBER_CATEGORY_NOT_CONFIGURED");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("NOT_SET");
        assertThat(groupCount()).isZero();
    }

    @Test
    @DisplayName("Categoría de pleno inactiva: se rechaza e informa qué hay que revisar")
    void categoriaDePlenoInactiva() {
        jdbc.update("UPDATE member_categories SET is_active = false WHERE id = ?", fullMemberCategory);

        HttpResponse<String> response = staff.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, null, ALL_MONTHS));

        Errors.verify(response, 409, "FULL_MEMBER_CATEGORY_NOT_CONFIGURED");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("INACTIVE");
        assertThat(groupCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Editar grupo
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Dejar vacío el nombre: al editar se rechaza y el nombre no cambia")
    void dejarVacioElNombre() {
        long id = createGroup(voley, "Sub-14", 16, incomeAccount);

        HttpResponse<String> response = staff.put("/api/discipline-groups/" + id,
                editRequest("   ", null, null, null, 16, incomeAccount));

        Errors.verify(response, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("name");
        assertThat(groupRow(id).get("name")).isEqualTo("Sub-14");
    }

    @Test
    @DisplayName("Mismas validaciones que al crear: el nombre repetido en la disciplina se rechaza al editar")
    void editarConNombreRepetido() {
        createGroup(voley, "Sub-16", null, incomeAccount);
        long id = createGroup(voley, "Sub-14", null, incomeAccount);

        HttpResponse<String> response = staff.put("/api/discipline-groups/" + id,
                editRequest("Sub-16", null, null, null, null, incomeAccount));

        Errors.verify(response, 409, "DUPLICATE_VALUE");
        assertThat((List<String>) JsonPath.read(response.body(), "$.details.fields")).containsExactly("name");
        assertThat(groupRow(id).get("name")).isEqualTo("Sub-14");
    }

    @Test
    @DisplayName("Mismas validaciones que al crear: rango invertido y cupo no positivo se rechazan al editar")
    void editarConRangoOCupoInvalidos() {
        long id = createGroup(voley, "Sub-14", 16, incomeAccount);

        Errors.verify(staff.put("/api/discipline-groups/" + id,
                editRequest("Sub-14", 14, 12, null, 16, incomeAccount)), 400, "INVALID_AGE_RANGE");
        HttpResponse<String> capacity = staff.put("/api/discipline-groups/" + id,
                editRequest("Sub-14", null, null, null, 0, incomeAccount));
        Errors.verify(capacity, 400, "VALIDATION_ERROR");
        assertThat((List<String>) JsonPath.read(capacity.body(), "$.details.fields")).containsExactly("capacity");

        Map<String, Object> row = groupRow(id);
        assertThat(row.get("min_age")).isNull();
        assertThat(((Number) row.get("capacity")).intValue()).isEqualTo(16);
    }

    @Test
    @DisplayName("Mismas validaciones que al crear: la cuenta inactiva se rechaza al editar y la cuenta no cambia")
    void editarConCuentaInvalida() {
        long id = createGroup(voley, "Sub-14", null, incomeAccount);
        long inactive = createPlanAccount("4.1.2.07.009", "Vóley viejo", "INCOME", true, false);

        HttpResponse<String> response = staff.put("/api/discipline-groups/" + id,
                editRequest("Sub-14", null, null, null, null, inactive));

        Errors.verify(response, 409, "INVALID_ACCOUNT");
        assertThat((String) JsonPath.read(response.body(), "$.details.reason")).isEqualTo("INACTIVE");
        assertThat(((Number) groupRow(id).get("income_account_id")).longValue()).isEqualTo(incomeAccount);
    }

    @Test
    @DisplayName("Bajar el cupo por debajo de los inscriptos: se acepta y se informan los inscriptos activos")
    void bajarElCupoPorDebajoDeLosInscriptos() {
        long id = createGroup(voley, "Sub-14", 16, incomeAccount);
        enroll(createMember(1), id, null);
        enroll(createMember(2), id, null);
        enroll(createMember(3), id, today.plusDays(10)); // termina más adelante: sigue activa
        enroll(createMember(4), id, today.minusDays(30)); // ya terminó: no cuenta

        HttpResponse<String> response = staff.put("/api/discipline-groups/" + id,
                editRequest("Sub-14", null, null, null, 2, incomeAccount));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(((Number) JsonPath.read(response.body(), "$.capacity")).intValue()).isEqualTo(2);
        assertThat(((Number) JsonPath.read(response.body(), "$.activeEnrollments")).intValue()).isEqualTo(3);
        assertThat(((Number) groupRow(id).get("capacity")).intValue()).isEqualTo(2);
    }

    @Test
    @DisplayName("Renombrar no cambia lo emitido: la descripción de los cargos sigue igual")
    void renombrarNoCambiaLoEmitido() {
        long id = createGroup(voley, "Sub-14", null, incomeAccount);
        long charge = createChargeFor(id, incomeAccount, "Vóley Sub-14 - Marzo 2026");

        HttpResponse<String> response = staff.put("/api/discipline-groups/" + id,
                editRequest("Sub-14 femenino", null, null, null, null, incomeAccount));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(groupRow(id).get("name")).isEqualTo("Sub-14 femenino");
        assertThat(jdbc.queryForObject("SELECT description FROM charges WHERE id = ?", String.class, charge))
                .isEqualTo("Vóley Sub-14 - Marzo 2026");
    }

    @Test
    @DisplayName("Cambiar la cuenta no cambia lo emitido: los cargos siguen en la cuenta anterior")
    void cambiarLaCuentaNoCambiaLoEmitido() {
        long other = createPlanAccount("4.1.2.07.002", "Vóley masculino", "INCOME", true, true);
        long id = createGroup(voley, "Sub-14", null, incomeAccount);
        long charge = createChargeFor(id, incomeAccount, "Vóley Sub-14 - Marzo 2026");

        HttpResponse<String> response = staff.put("/api/discipline-groups/" + id,
                editRequest("Sub-14", null, null, null, null, other));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(((Number) groupRow(id).get("income_account_id")).longValue()).isEqualTo(other);
        assertThat(jdbc.queryForObject("SELECT income_account_id FROM charges WHERE id = ?", Long.class, charge))
                .isEqualTo(incomeAccount);
    }

    @Test
    @DisplayName("Meses de cobro, precios y conceptos: editar los otros datos no los toca, ni la disciplina")
    void editarNoTocaMesesPreciosNiConceptos() {
        long id = createGroup(voley, "Sub-14", 16, incomeAccount);
        jdbc.update("DELETE FROM group_billing_months WHERE discipline_group_id = ? AND month IN (1, 2)", id);

        HttpResponse<String> response = staff.put("/api/discipline-groups/" + id,
                editRequest("Sub-14 mixto", 12, 14, "MIXED", 20, incomeAccount));

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> row = groupRow(id);
        assertThat(row.get("name")).isEqualTo("Sub-14 mixto");
        assertThat(((Number) row.get("min_age")).intValue()).isEqualTo(12);
        assertThat(((Number) row.get("max_age")).intValue()).isEqualTo(14);
        assertThat(row.get("gender").toString()).isEqualTo("MIXED");
        assertThat(((Number) row.get("capacity")).intValue()).isEqualTo(20);
        assertThat(((Number) row.get("discipline_id")).longValue()).isEqualTo(voley);
        assertThat(billingMonths(id)).containsExactly(3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
        assertThat(conceptsOf(id)).hasSize(3);
        List<Map<String, Object>> prices = pricesOf(conceptIdNamed(id, null));
        assertThat(prices).hasSize(1);
        assertThat(decimal(prices.get(0).get("amount"))).isEqualByComparingTo("9000");
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo secretaría y administrador: el contador no puede crear ni editar, el administrador sí")
    void soloSecretariaYAdministrador() {
        long id = createGroup(voley, "Sub-14", null, incomeAccount);
        data.createUser("contador@gmail.com", PASSWORD_HASH, true, "ACCOUNTANT");
        data.createUser("admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        Client accountant = loggedIn("contador@gmail.com");
        Client admin = loggedIn("admin@gmail.com");

        Errors.verify(accountant.post("/api/discipline-groups",
                createRequest(voley, "Sub-16", null, null, null, null, null, null, ALL_MONTHS)), 403, "FORBIDDEN");
        Errors.verify(accountant.put("/api/discipline-groups/" + id,
                editRequest("Otro nombre", null, null, null, null, incomeAccount)), 403, "FORBIDDEN");
        assertThat(groupCount()).isEqualTo(1);
        assertThat(groupRow(id).get("name")).isEqualTo("Sub-14");

        assertThat(admin.post("/api/discipline-groups",
                createRequest(voley, "Sub-16", null, null, null, null, null, null, ALL_MONTHS)).statusCode())
                .isEqualTo(201);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Ver un grupo: trae sus datos, la disciplina, la cuenta, los meses y los inscriptos activos")
    void verUnGrupo() {
        long id = createGroup(voley, "Sub-14", 16, incomeAccount);
        jdbc.update("UPDATE discipline_groups SET min_age = 12, max_age = 14, gender = 'FEMALE' WHERE id = ?", id);
        jdbc.update("DELETE FROM group_billing_months WHERE discipline_group_id = ? AND month = 1", id);
        enroll(createMember(1), id, null);

        HttpResponse<String> response = staff.get("/api/discipline-groups/" + id);

        assertThat(response.statusCode()).isEqualTo(200);
        String body = response.body();
        assertThat(((Number) JsonPath.read(body, "$.discipline.id")).longValue()).isEqualTo(voley);
        assertThat((String) JsonPath.read(body, "$.discipline.name")).isEqualTo("Vóley");
        assertThat((Boolean) JsonPath.read(body, "$.discipline.isActive")).isTrue();
        assertThat((String) JsonPath.read(body, "$.name")).isEqualTo("Sub-14");
        assertThat(((Number) JsonPath.read(body, "$.minAge")).intValue()).isEqualTo(12);
        assertThat(((Number) JsonPath.read(body, "$.maxAge")).intValue()).isEqualTo(14);
        assertThat((String) JsonPath.read(body, "$.gender")).isEqualTo("FEMALE");
        assertThat(((Number) JsonPath.read(body, "$.capacity")).intValue()).isEqualTo(16);
        assertThat((Boolean) JsonPath.read(body, "$.isActive")).isTrue();
        assertThat(((Number) JsonPath.read(body, "$.incomeAccount.id")).longValue()).isEqualTo(incomeAccount);
        assertThat((String) JsonPath.read(body, "$.incomeAccount.numberCode")).isEqualTo("4.1.2.07.001");
        assertThat((String) JsonPath.read(body, "$.incomeAccount.name")).isEqualTo("Vóley femenino");
        assertThat((List<Integer>) JsonPath.read(body, "$.billingMonths"))
                .containsExactlyInAnyOrder(2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
        assertThat(((Number) JsonPath.read(body, "$.activeEnrollments")).intValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("Grupo inexistente: editar responde 404 GROUP_NOT_FOUND")
    void grupoInexistente() {
        HttpResponse<String> response = staff.put("/api/discipline-groups/9999",
                editRequest("Sub-14", null, null, null, null, null));

        Errors.verify(response, 404, "GROUP_NOT_FOUND");
    }

    @Test
    @DisplayName("Sin sesión: crear responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Client anonymous = new Client(port);

        HttpResponse<String> response = anonymous.post("/api/discipline-groups",
                createRequest(voley, "Sub-14", null, null, null, null, null, null, ALL_MONTHS));

        Errors.verify(response, 401, "UNAUTHENTICATED");
        assertThat(groupCount()).isZero();
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia (pedidos y datos con SQL directo)
    // ------------------------------------------------------------------

    private static String json(Object value) {
        if (value == null) {
            return "null";
        }
        return value instanceof String text ? "\"" + text + "\"" : value.toString();
    }

    private static String createRequest(Long disciplineId, String name, Integer minAge, Integer maxAge,
            String gender, Integer capacity, Long accountId, Integer price, String months) {
        return """
                { "disciplineId": %s, "name": %s, "minAge": %s, "maxAge": %s, "gender": %s,
                  "capacity": %s, "incomeAccountId": %s, "price": %s, "billingMonths": %s }
                """.formatted(json(disciplineId), json(name), json(minAge), json(maxAge), json(gender),
                json(capacity), json(accountId), json(price), months);
    }

    private static String editRequest(String name, Integer minAge, Integer maxAge, String gender,
            Integer capacity, Long accountId) {
        return """
                { "name": %s, "minAge": %s, "maxAge": %s, "gender": %s,
                  "capacity": %s, "incomeAccountId": %s }
                """.formatted(json(name), json(minAge), json(maxAge), json(gender), json(capacity),
                json(accountId));
    }

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    private long createdId(HttpResponse<String> response) {
        assertThat(response.statusCode()).as("el alta del grupo").isEqualTo(201);
        return ((Number) JsonPath.read(response.body(), "$.id")).longValue();
    }

    private long createPlanAccount(String numberCode, String name, String type, boolean postable, boolean active) {
        return jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type, is_postable, is_active) "
                        + "VALUES (?, ?, CAST(? AS account_type), ?, ?) RETURNING id",
                Long.class, numberCode, name, type, postable, active);
    }

    private long createDiscipline(String name, boolean active, Long accountId, String fee) {
        return jdbc.queryForObject(
                "INSERT INTO disciplines (name, icon, color_hex, suggested_fee_amount, "
                        + "default_income_account_id, is_active) "
                        + "VALUES (?, 'tabler:ball-volleyball', '#B45309', CAST(? AS numeric), ?, ?) RETURNING id",
                Long.class, name, fee, accountId, active);
    }

    /**
     * Crea un grupo como quedaría después del alta: con los doce meses de cobro,
     * sus tres conceptos y el general con un precio de $9.000.
     */
    private long createGroup(long disciplineId, String name, Integer capacity, Long accountId) {
        long id = jdbc.queryForObject(
                "INSERT INTO discipline_groups (discipline_id, name, capacity, income_account_id) "
                        + "VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, disciplineId, name, capacity, accountId);
        jdbc.update("INSERT INTO group_billing_months (discipline_group_id, month) "
                + "SELECT ?, m FROM generate_series(1, 12) AS m", id);
        long general = jdbc.queryForObject(
                "INSERT INTO billable_concepts (charge_type, discipline_group_id, is_default) "
                        + "VALUES ('ACTIVITY', ?, true) RETURNING id", Long.class, id);
        jdbc.update("INSERT INTO billable_concepts (charge_type, discipline_group_id, member_category_id, name) "
                + "VALUES ('ACTIVITY', ?, ?, 'Socio pleno')", id, fullMemberCategory);
        jdbc.update("INSERT INTO billable_concepts (charge_type, discipline_group_id, name) "
                + "VALUES ('ACTIVITY', ?, 'Medio mes')", id);
        jdbc.update("INSERT INTO concept_prices (concept_id, amount, valid_from) "
                + "VALUES (?, 9000, DATE '2026-01-01')", general);
        return id;
    }

    /** Un socio activo de la categoría de pleno. Devuelve el id del socio. */
    private long createMember(int n) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name) VALUES ('Socio', ?) RETURNING id",
                Long.class, "Número " + n);
        return jdbc.queryForObject(
                "INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                        + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01') RETURNING id",
                Long.class, person, 1900 + n, fullMemberCategory);
    }

    /** Inscribe al socio en el grupo. Con {@code endedOn} nulo, la inscripción no tiene fin. */
    private long enroll(long memberId, long groupId, LocalDate endedOn) {
        return jdbc.queryForObject(
                "INSERT INTO enrollments (member_id, discipline_group_id, concept_id, enrolled_on, ended_on) "
                        + "VALUES (?, ?, ?, DATE '2025-03-01', ?) RETURNING id",
                Long.class, memberId, groupId, conceptIdNamed(groupId, null),
                endedOn == null ? null : java.sql.Date.valueOf(endedOn));
    }

    /** Un cargo de cuota del grupo, con su socio inscripto. Devuelve el id del cargo. */
    private long createChargeFor(long groupId, long accountId, String description) {
        long member = createMember(50);
        long enrollment = enroll(member, groupId, null);
        long person = jdbc.queryForObject("SELECT person_id FROM members WHERE id = ?", Long.class, member);
        long period = jdbc.queryForObject(
                "INSERT INTO billing_periods (year, month, due_date) VALUES (2026, 3, DATE '2026-03-10') "
                        + "RETURNING id", Long.class);
        return jdbc.queryForObject(
                "INSERT INTO charges (billing_period_id, member_id, billed_to_person_id, charge_type, "
                        + "enrollment_id, concept_id, description, amount, income_account_id) "
                        + "VALUES (?, ?, ?, 'ACTIVITY', ?, ?, ?, 9000, ?) RETURNING id",
                Long.class, period, member, person, enrollment, conceptIdNamed(groupId, null),
                description, accountId);
    }

    private Map<String, Object> groupRow(long id) {
        return jdbc.queryForMap("SELECT * FROM discipline_groups WHERE id = ?", id);
    }

    private int groupCount() {
        return jdbc.queryForObject("SELECT count(*) FROM discipline_groups", Integer.class);
    }

    private List<Integer> billingMonths(long groupId) {
        return jdbc.queryForList(
                "SELECT month FROM group_billing_months WHERE discipline_group_id = ? ORDER BY month",
                Integer.class, groupId);
    }

    private List<Map<String, Object>> conceptsOf(long groupId) {
        return jdbc.queryForList(
                "SELECT * FROM billable_concepts WHERE discipline_group_id = ? ORDER BY id", groupId);
    }

    /** El concepto del grupo con ese agregado; con {@code name} nulo, el que no tiene agregado. */
    private long conceptIdNamed(long groupId, String name) {
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM billable_concepts WHERE discipline_group_id = ? AND name IS NOT DISTINCT FROM CAST(? AS varchar)",
                Long.class, groupId, name);
        assertThat(ids).as("el concepto «%s» del grupo", name == null ? "general" : name).hasSize(1);
        return ids.get(0);
    }

    private Long categoryOfConcept(long conceptId) {
        return jdbc.queryForObject("SELECT member_category_id FROM billable_concepts WHERE id = ?",
                Long.class, conceptId);
    }

    private List<Map<String, Object>> pricesOf(long conceptId) {
        return jdbc.queryForList("SELECT amount, valid_from FROM concept_prices WHERE concept_id = ?", conceptId);
    }

    /** Convierte un número (entero, decimal o texto) a BigDecimal para comparar importes. */
    private BigDecimal decimal(Object value) {
        assertThat(value).as("importe").isNotNull();
        return new BigDecimal(value.toString());
    }
}
