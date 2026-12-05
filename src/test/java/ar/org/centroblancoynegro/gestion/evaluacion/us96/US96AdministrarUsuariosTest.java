package ar.org.centroblancoynegro.gestion.evaluacion.us96;

import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD;
import static ar.org.centroblancoynegro.gestion.evaluacion.soporte.TestData.PASSWORD_HASH;
import static org.assertj.core.api.Assertions.assertThat;

import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Client;
import ar.org.centroblancoynegro.gestion.evaluacion.soporte.Errors;
import com.jayway.jsonpath.JsonPath;
import java.net.http.HttpResponse;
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
 * Tests ocultos de la US-96 · Administrar usuarios y roles.
 *
 * Son de caja negra: preparan los datos con SQL directo y hablan con la
 * aplicación solo por HTTP, como lo haría el navegador.
 * Cubren los criterios de backend; "Acciones disponibles" y "Correo sugerido"
 * son de la pantalla y van en la lista de verificación.
 *
 * Los cierres de sesión se verifican por su efecto: la sesión vieja deja de
 * servir (401) y al volver a entrar se ven los datos nuevos.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("US-96 · Administrar usuarios y roles")
class US96AdministrarUsuariosTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    /** Un navegador con la sesión del administrador ya iniciada. */
    Client admin;

    long adminId;

    @BeforeEach
    void setUpDatabase() {
        // CASCADE vacía también todo lo que apunta a estas tablas.
        jdbc.execute("TRUNCATE user_roles, users, people, email_deliveries, collectors, payments, "
                + "financial_accounts, payment_methods, accounts, member_categories RESTART IDENTITY CASCADE");

        adminId = createUser("María", "Gauna", "admin@gmail.com", PASSWORD_HASH, true, "ADMIN");
        admin = loggedIn("admin@gmail.com");
    }

    // ------------------------------------------------------------------
    //  Ver
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Listado: trae todos los usuarios, activos y desactivados, con nombre, correo, roles y último ingreso")
    void listado() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF", "COLLECTOR");
        createUser("Jorge", "Almada", "jorge@correo.com", PASSWORD_HASH, false, "STAFF");
        jdbc.update("UPDATE users SET last_login_at = TIMESTAMPTZ '2026-12-03 18:05:00-03' WHERE id = ?", carlos);

        HttpResponse<String> response = admin.get("/api/users");

        assertThat(response.statusCode()).isEqualTo(200);
        List<String> emails = JsonPath.read(response.body(), "$[*].email");
        assertThat(emails).containsExactlyInAnyOrder("admin@gmail.com", "carlos@correo.com", "jorge@correo.com");

        String body = response.body();
        assertThat(field(body, "carlos@correo.com", "person.firstName")).isEqualTo("Carlos");
        assertThat(field(body, "carlos@correo.com", "person.lastName")).isEqualTo("Ibáñez");
        List<String> roles = JsonPath.read(body, "$[?(@.email == 'carlos@correo.com')].roles[*]");
        assertThat(roles).containsExactlyInAnyOrder("STAFF", "COLLECTOR");
        assertThat(field(body, "carlos@correo.com", "lastLoginAt")).isNotNull();
        assertThat(field(body, "jorge@correo.com", "lastLoginAt")).isNull();
    }

    @Test
    @DisplayName("Estado: activo, sin activar, bloqueado (con la hora) o desactivado")
    void estados() {
        createUser("Carlos", "Ibáñez", "activo@correo.com", PASSWORD_HASH, true, "STAFF");
        createUser("Lucía", "Ferreyra", "sinactivar@correo.com", null, true, "STAFF");
        long locked = createUser("Jorge", "Medina", "bloqueado@correo.com", PASSWORD_HASH, true, "GATEKEEPER");
        jdbc.update("UPDATE users SET locked_until = now() + INTERVAL '1 hour', failed_login_attempts = 5 "
                + "WHERE id = ?", locked);
        createUser("Jorge", "Almada", "desactivado@correo.com", PASSWORD_HASH, false, "STAFF");

        String body = admin.get("/api/users").body();

        assertThat(field(body, "activo@correo.com", "status")).isEqualTo("ACTIVE");
        assertThat(field(body, "sinactivar@correo.com", "status")).isEqualTo("PENDING");
        assertThat(field(body, "bloqueado@correo.com", "status")).isEqualTo("LOCKED");
        assertThat(field(body, "bloqueado@correo.com", "lockedUntil")).isNotNull();
        assertThat(field(body, "desactivado@correo.com", "status")).isEqualTo("INACTIVE");
    }

    @Test
    @DisplayName("Estado: si corresponden varios, gana desactivado, después bloqueado, después sin activar")
    void estadoQueGana() {
        createUser("Natalia", "Correa", "desactivada.sinactivar@correo.com", null, false, "STAFF");
        long both = createUser("Jorge", "Medina", "bloqueado.desactivado@correo.com", PASSWORD_HASH, false, "STAFF");
        long lockedPending = createUser("Lucía", "Ferreyra", "bloqueado.sinactivar@correo.com", null, true, "STAFF");
        jdbc.update("UPDATE users SET locked_until = now() + INTERVAL '1 hour' WHERE id IN (?, ?)", both, lockedPending);

        String body = admin.get("/api/users").body();

        assertThat(field(body, "desactivada.sinactivar@correo.com", "status")).isEqualTo("INACTIVE");
        assertThat(field(body, "bloqueado.desactivado@correo.com", "status")).isEqualTo("INACTIVE");
        assertThat(field(body, "bloqueado.sinactivar@correo.com", "status")).isEqualTo("LOCKED");
    }

    // ------------------------------------------------------------------
    //  Alta
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Alta válida: el usuario queda sin contraseña y con un correo de invitación en cola; el enlace vence a las 12 horas")
    void altaValida() {
        long person = createPerson("Lucía", "Ferreyra", "38402915");

        HttpResponse<String> response = admin.post("/api/users", """
                { "personId": %d, "person": null, "email": "lucia@correo.com", "roles": ["STAFF", "COLLECTOR"] }
                """.formatted(person));

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(response.headers().firstValue("Location"))
                .hasValueSatisfying(location -> assertThat(location).endsWith("/api/users/" + id));
        assertThat((String) JsonPath.read(response.body(), "$.status")).isEqualTo("PENDING");

        Map<String, Object> user = userRow(id);
        assertThat(((Number) user.get("person_id")).longValue()).isEqualTo(person);
        assertThat(user.get("password_hash")).isNull();
        assertThat(user.get("is_active")).isEqualTo(true);
        assertThat(rolesOf(id)).containsExactlyInAnyOrder("STAFF", "COLLECTOR");
        assertThat(user.get("password_token")).isNotNull();
        assertThat(linkExpiresInTwelveHours(id)).isTrue();
        assertThat(pendingEmails("lucia@correo.com", "INVITATION")).isEqualTo(1);
    }

    @Test
    @DisplayName("Buscar la persona: el buscador trae personas socias y no socias, y marca a las que ya tienen usuario")
    void buscarLaPersona() {
        long noMember = createPerson("Jorge Luis", "Paz", "31775069");
        long member = createPerson("Jorge", "Paz Medina", "29187402");
        createMember(member, 1392);
        long withUser = createUser("Jorge", "Paz Almada", "jorge@correo.com", PASSWORD_HASH, false, "STAFF");

        HttpResponse<String> response = admin.get("/api/people/search?q=Paz");

        assertThat(response.statusCode()).isEqualTo(200);
        String body = response.body();
        List<Number> ids = JsonPath.read(body, "$[*].id");
        long withUserPerson = personOf(withUser);
        assertThat(ids).extracting(Number::longValue).contains(noMember, member, withUserPerson);
        List<Object> noUser = JsonPath.read(body, "$[?(@.id == " + noMember + ")].user");
        assertThat(noUser).containsExactly((Object) null);
        List<Number> userIds = JsonPath.read(body, "$[?(@.id == " + withUserPerson + ")].user.id");
        assertThat(userIds).extracting(Number::longValue).containsExactly(withUser);
        List<Boolean> active = JsonPath.read(body, "$[?(@.id == " + withUserPerson + ")].user.isActive");
        assertThat(active).containsExactly(false);
    }

    @Test
    @DisplayName("Crear la persona: la persona y el usuario se crean en una sola operación")
    void crearLaPersona() {
        int peopleBefore = personCount();

        HttpResponse<String> response = admin.post("/api/users", """
                { "personId": null,
                  "person": { "firstName": "Natalia", "lastName": "Correa", "documentType": null, "documentNumber": null },
                  "email": "natalia@correo.com", "roles": ["ACCOUNTANT"] }
                """);

        assertThat(response.statusCode()).isEqualTo(201);
        long id = ((Number) JsonPath.read(response.body(), "$.id")).longValue();
        assertThat(personCount()).isEqualTo(peopleBefore + 1);
        Map<String, Object> person = jdbc.queryForMap("SELECT first_name, last_name FROM people WHERE id = ?",
                personOf(id));
        assertThat(person.get("first_name")).isEqualTo("Natalia");
        assertThat(person.get("last_name")).isEqualTo("Correa");
    }

    @Test
    @DisplayName("Persona con usuario: no se le puede crear otro, aunque el que tiene esté desactivado")
    void personaConUsuario() {
        long existing = createUser("Jorge", "Almada", "jorge@correo.com", PASSWORD_HASH, false, "STAFF");
        int usersBefore = userCount();

        HttpResponse<String> response = admin.post("/api/users", """
                { "personId": %d, "person": null, "email": "otro@correo.com", "roles": ["STAFF"] }
                """.formatted(personOf(existing)));

        Errors.verify(response, 409, "PERSON_ALREADY_HAS_USER");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.user.id")).longValue()).isEqualTo(existing);
        assertThat((Boolean) JsonPath.read(response.body(), "$.details.user.isActive")).isFalse();
        assertThat(userCount()).isEqualTo(usersBefore);
    }

    @Test
    @DisplayName("Correo repetido: se rechaza aunque cambien las mayúsculas, e informa quién lo usa")
    void correoRepetido() {
        long julieta = createUser("Julieta", "Ríos", "julieta.rios@correo.com", PASSWORD_HASH, true, "ACCOUNTANT");
        long person = createPerson("Lucía", "Ferreyra", "38402915");
        int usersBefore = userCount();

        HttpResponse<String> response = admin.post("/api/users", """
                { "personId": %d, "person": null, "email": "Julieta.Rios@Correo.com", "roles": ["STAFF"] }
                """.formatted(person));

        Errors.verify(response, 409, "DUPLICATE_EMAIL");
        assertThat(((Number) JsonPath.read(response.body(), "$.details.user.id")).longValue()).isEqualTo(julieta);
        assertThat((String) JsonPath.read(response.body(), "$.details.user.firstName")).isEqualTo("Julieta");
        assertThat((String) JsonPath.read(response.body(), "$.details.user.lastName")).isEqualTo("Ríos");
        assertThat(userCount()).isEqualTo(usersBefore);
    }

    @Test
    @DisplayName("Roles que se ofrecen: profesor y socio no se aceptan")
    void rolesNoOfrecidos() {
        long person = createPerson("Lucía", "Ferreyra", "38402915");

        for (String role : List.of("TEACHER", "MEMBER")) {
            HttpResponse<String> response = admin.post("/api/users", """
                    { "personId": %d, "person": null, "email": "lucia@correo.com", "roles": ["%s"] }
                    """.formatted(person, role));

            Errors.verify(response, 400, "VALIDATION_ERROR");
            List<String> fields = JsonPath.read(response.body(), "$.details.fields");
            assertThat(fields).contains("roles");
        }
        assertThat(userCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Datos obligatorios: sin persona, correo ni roles se rechaza y se señalan")
    void datosObligatorios() {
        HttpResponse<String> response = admin.post("/api/users", """
                { "personId": null, "person": null, "email": "", "roles": [] }
                """);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).contains("personId", "email", "roles");
        assertThat(userCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Cobrador sin alta: el buscador y el listado dicen si la persona tiene alta de cobrador activa")
    void cobradorSinAlta() {
        long collector = createPerson("Carlos", "Ibáñez", "25873106");
        long notCollector = createPerson("Camila", "Ibáñez", "40111222");
        long formerCollector = createPerson("Ramón", "Ibáñez", "17888999");
        long financialAccount = createFinancialAccount();
        jdbc.update("INSERT INTO collectors (person_id, financial_account_id) VALUES (?, ?)", collector, financialAccount);
        jdbc.update("INSERT INTO collectors (person_id, financial_account_id, is_active) VALUES (?, ?, false)",
                formerCollector, financialAccount);
        createUserFor(collector, "carlos@correo.com", "COLLECTOR");

        String search = admin.get("/api/people/search?q=Ibáñez").body();

        assertThat(searchFlag(search, collector)).isTrue();
        assertThat(searchFlag(search, notCollector)).isFalse();
        assertThat(searchFlag(search, formerCollector)).isFalse();

        String users = admin.get("/api/users").body();
        assertThat(field(users, "carlos@correo.com", "person.isCollector")).isEqualTo(true);
    }

    @Test
    @DisplayName("Atomicidad: si el correo está repetido, tampoco queda creada la persona nueva")
    void atomicidad() {
        createUser("Julieta", "Ríos", "julieta.rios@correo.com", PASSWORD_HASH, true, "ACCOUNTANT");
        int peopleBefore = personCount();

        HttpResponse<String> response = admin.post("/api/users", """
                { "personId": null,
                  "person": { "firstName": "Natalia", "lastName": "Correa", "documentType": null, "documentNumber": null },
                  "email": "julieta.rios@correo.com", "roles": ["STAFF"] }
                """);

        Errors.verify(response, 409, "DUPLICATE_EMAIL");
        assertThat(personCount()).isEqualTo(peopleBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM people WHERE last_name = 'Correa'", Integer.class))
                .isZero();
    }

    // ------------------------------------------------------------------
    //  Editar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Cambiar roles: queda con los roles nuevos")
    void cambiarRoles() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF", "COLLECTOR");

        HttpResponse<String> response = admin.put("/api/users/" + carlos, """
                { "email": "carlos@correo.com", "roles": ["STAFF", "ACCOUNTANT"] }
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(rolesOf(carlos)).containsExactlyInAnyOrder("STAFF", "ACCOUNTANT");
        List<String> roles = JsonPath.read(response.body(), "$.roles");
        assertThat(roles).containsExactlyInAnyOrder("STAFF", "ACCOUNTANT");
    }

    @Test
    @DisplayName("Al menos un rol: sin roles se rechaza y no cambia nada")
    void alMenosUnRol() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF");

        HttpResponse<String> response = admin.put("/api/users/" + carlos, """
                { "email": "carlos@correo.com", "roles": [] }
                """);

        Errors.verify(response, 400, "VALIDATION_ERROR");
        List<String> fields = JsonPath.read(response.body(), "$.details.fields");
        assertThat(fields).contains("roles");
        assertThat(rolesOf(carlos)).containsExactly("STAFF");
    }

    @Test
    @DisplayName("Cambiar roles cierra sus sesiones: la sesión abierta deja de servir y al volver a entrar tiene los roles nuevos")
    void cambiarRolesCierraSusSesiones() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF");
        Client carlosBrowser = loggedIn("carlos@correo.com");
        assertThat(carlosBrowser.me().statusCode()).isEqualTo(200);

        assertThat(admin.put("/api/users/" + carlos, """
                { "email": "carlos@correo.com", "roles": ["ACCOUNTANT"] }
                """).statusCode()).isEqualTo(200);

        Errors.verify(carlosBrowser.me(), 401, "UNAUTHENTICATED");
        HttpResponse<String> me = loggedIn("carlos@correo.com").me();
        List<String> roles = JsonPath.read(me.body(), "$.roles");
        assertThat(roles).containsExactly("ACCOUNTANT");
    }

    @Test
    @DisplayName("Cambiar el correo: entra con el nuevo y con el anterior no puede")
    void cambiarElCorreo() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF");

        assertThat(admin.put("/api/users/" + carlos, """
                { "email": "carlos.ibanez@correo.com", "roles": ["STAFF"] }
                """).statusCode()).isEqualTo(200);

        assertThat(new Client(port).login("carlos.ibanez@correo.com", PASSWORD).statusCode()).isEqualTo(204);
        Errors.verify(new Client(port).login("carlos@correo.com", PASSWORD), 401, "BAD_CREDENTIALS");
    }

    @Test
    @DisplayName("Cambiar el correo anula el enlace pendiente")
    void cambiarElCorreoAnulaElEnlace() {
        long lucia = createUser("Lucía", "Ferreyra", "lucia@correo.com", null, true, "STAFF");
        jdbc.update("UPDATE users SET password_token = 'hash-del-enlace', "
                + "password_token_expires = now() + INTERVAL '12 hours' WHERE id = ?", lucia);

        assertThat(admin.put("/api/users/" + lucia, """
                { "email": "lucia.ferreyra@correo.com", "roles": ["STAFF"] }
                """).statusCode()).isEqualTo(200);

        String token = jdbc.queryForObject("SELECT password_token FROM users WHERE id = ?", String.class, lucia);
        assertThat(token).isNotEqualTo("hash-del-enlace");
    }

    @Test
    @DisplayName("No me saco el rol de administrador: editando mi propio usuario se rechaza")
    void noMeSacoElRolDeAdministrador() {
        HttpResponse<String> response = admin.put("/api/users/" + adminId, """
                { "email": "admin@gmail.com", "roles": ["STAFF"] }
                """);

        Errors.verify(response, 409, "CANNOT_REMOVE_OWN_ADMIN");
        assertThat(rolesOf(adminId)).containsExactly("ADMIN");
    }

    // ------------------------------------------------------------------
    //  Desactivar y reactivar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Desactivar: el usuario no puede entrar")
    void desactivar() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF");

        HttpResponse<String> response = admin.post("/api/users/" + carlos + "/deactivate", "{}");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.status")).isEqualTo("INACTIVE");
        assertThat(userRow(carlos).get("is_active")).isEqualTo(false);
        assertThat(new Client(port).login("carlos@correo.com", PASSWORD).statusCode()).isNotEqualTo(204);
    }

    @Test
    @DisplayName("Desactivar cierra sus sesiones: la sesión abierta deja de servir en ese momento")
    void desactivarCierraSusSesiones() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF");
        Client carlosBrowser = loggedIn("carlos@correo.com");

        assertThat(admin.post("/api/users/" + carlos + "/deactivate", "{}").statusCode()).isEqualTo(200);

        Errors.verify(carlosBrowser.me(), 401, "UNAUTHENTICATED");
    }

    @Test
    @DisplayName("No me desactivo: desactivar mi propio usuario se rechaza")
    void noMeDesactivo() {
        HttpResponse<String> response = admin.post("/api/users/" + adminId + "/deactivate", "{}");

        Errors.verify(response, 409, "CANNOT_DEACTIVATE_SELF");
        assertThat(userRow(adminId).get("is_active")).isEqualTo(true);
        assertThat(admin.me().statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("Reactivar: vuelve a entrar con la misma contraseña")
    void reactivar() {
        long jorge = createUser("Jorge", "Almada", "jorge@correo.com", PASSWORD_HASH, false, "STAFF");

        HttpResponse<String> response = admin.post("/api/users/" + jorge + "/reactivate", "{}");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.status")).isEqualTo("ACTIVE");
        assertThat(new Client(port).login("jorge@correo.com", PASSWORD).statusCode()).isEqualTo(204);
    }

    @Test
    @DisplayName("Reactivar: si nunca definió su contraseña, queda sin activar")
    void reactivarSinContrasena() {
        long natalia = createUser("Natalia", "Correa", "natalia@correo.com", null, false, "STAFF");

        HttpResponse<String> response = admin.post("/api/users/" + natalia + "/reactivate", "{}");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.status")).isEqualTo("PENDING");
        assertThat(userRow(natalia).get("is_active")).isEqualTo(true);
    }

    // ------------------------------------------------------------------
    //  Ayudar a entrar
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Desbloquear: puede entrar en ese momento y sus intentos fallidos vuelven a cero")
    void desbloquear() {
        long jorge = createUser("Jorge", "Medina", "jorge@correo.com", PASSWORD_HASH, true, "GATEKEEPER");
        jdbc.update("UPDATE users SET locked_until = now() + INTERVAL '1 hour', failed_login_attempts = 5 "
                + "WHERE id = ?", jorge);

        HttpResponse<String> response = admin.post("/api/users/" + jorge + "/unlock", "{}");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(response.body(), "$.status")).isEqualTo("ACTIVE");
        Map<String, Object> user = userRow(jorge);
        assertThat(user.get("locked_until")).isNull();
        assertThat(((Number) user.get("failed_login_attempts")).intValue()).isZero();
        assertThat(new Client(port).login("jorge@correo.com", PASSWORD).statusCode()).isEqualTo(204);
    }

    @Test
    @DisplayName("Reenviar el enlace: queda en cola una invitación con un enlace nuevo y el anterior deja de servir")
    void reenviarElEnlace() {
        long lucia = createUser("Lucía", "Ferreyra", "lucia@correo.com", null, true, "STAFF");
        jdbc.update("UPDATE users SET password_token = 'hash-del-enlace', "
                + "password_token_expires = now() + INTERVAL '1 hour' WHERE id = ?", lucia);

        HttpResponse<String> response = admin.post("/api/users/" + lucia + "/send-link", "{}");

        assertThat(response.statusCode()).isEqualTo(200);
        String token = jdbc.queryForObject("SELECT password_token FROM users WHERE id = ?", String.class, lucia);
        assertThat(token).isNotNull().isNotEqualTo("hash-del-enlace");
        assertThat(linkExpiresInTwelveHours(lucia)).isTrue();
        assertThat(pendingEmails("lucia@correo.com", "INVITATION")).isEqualTo(1);
    }

    @Test
    @DisplayName("Reenviar el enlace: a quien ya tiene contraseña le llega el correo de cambio de contraseña")
    void reenviarAQuienTieneContrasena() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF");

        assertThat(admin.post("/api/users/" + carlos + "/send-link", "{}").statusCode()).isEqualTo(200);

        assertThat(pendingEmails("carlos@correo.com", "PASSWORD_RESET")).isEqualTo(1);
        assertThat(pendingEmails("carlos@correo.com", "INVITATION")).isZero();
        assertThat(linkExpiresInTwelveHours(carlos)).isTrue();
    }

    @Test
    @DisplayName("La contraseña sigue hasta que use el enlace: después de enviarle el enlace puede entrar con la que tiene")
    void laContrasenaSigueHastaQueUseElEnlace() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF");

        assertThat(admin.post("/api/users/" + carlos + "/send-link", "{}").statusCode()).isEqualTo(200);

        assertThat(userRow(carlos).get("password_hash")).isEqualTo(PASSWORD_HASH);
        assertThat(new Client(port).login("carlos@correo.com", PASSWORD).statusCode()).isEqualTo(204);
    }

    // ------------------------------------------------------------------
    //  Lo que no toca
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Lo registrado sigue a su nombre: al desactivarlo, el pago que registró sigue apuntando a él")
    void loRegistradoSigueASuNombre() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF");
        long payment = createPaymentReceivedBy(carlos);

        assertThat(admin.post("/api/users/" + carlos + "/deactivate", "{}").statusCode()).isEqualTo(200);

        Long receivedBy = jdbc.queryForObject("SELECT received_by_user_id FROM payments WHERE id = ?",
                Long.class, payment);
        assertThat(receivedBy).isEqualTo(carlos);
        assertThat(userCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("Sin borrado: no hay forma de borrar un usuario")
    void sinBorrado() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF");

        HttpResponse<String> response = admin.delete("/api/users/" + carlos);

        assertThat(response.statusCode()).isGreaterThanOrEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE id = ?", Integer.class, carlos))
                .isEqualTo(1);
    }

    // ------------------------------------------------------------------
    //  Permisos
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Solo administrador: la secretaría no puede ver, crear ni editar usuarios")
    void soloAdministrador() {
        long carlos = createUser("Carlos", "Ibáñez", "carlos@correo.com", PASSWORD_HASH, true, "STAFF");
        long person = createPerson("Lucía", "Ferreyra", "38402915");
        Client staff = loggedIn("carlos@correo.com");

        Errors.verify(staff.get("/api/users"), 403, "FORBIDDEN");
        Errors.verify(staff.post("/api/users", """
                { "personId": %d, "person": null, "email": "lucia@correo.com", "roles": ["STAFF"] }
                """.formatted(person)), 403, "FORBIDDEN");
        Errors.verify(staff.put("/api/users/" + carlos, """
                { "email": "carlos@correo.com", "roles": ["ADMIN"] }
                """), 403, "FORBIDDEN");
        Errors.verify(staff.post("/api/users/" + adminId + "/deactivate", "{}"), 403, "FORBIDDEN");

        assertThat(userCount()).isEqualTo(2);
        assertThat(rolesOf(carlos)).containsExactly("STAFF");
        assertThat(userRow(adminId).get("is_active")).isEqualTo(true);
    }

    // ------------------------------------------------------------------
    //  Contrato
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sin sesión: el listado responde 401 UNAUTHENTICATED")
    void sinSesion() {
        Errors.verify(new Client(port).get("/api/users"), 401, "UNAUTHENTICATED");
    }

    // ------------------------------------------------------------------
    //  Ayudas de esta historia
    // ------------------------------------------------------------------

    private Client loggedIn(String email) {
        Client client = new Client(port);
        assertThat(client.login(email, PASSWORD).statusCode()).isEqualTo(204);
        return client;
    }

    /** Un campo del usuario con ese correo en la respuesta del listado. */
    private Object field(String body, String email, String path) {
        List<Object> values = JsonPath.read(body, "$[?(@.email == '" + email + "')]." + path);
        assertThat(values).as("usuario %s en el listado", email).hasSize(1);
        return values.get(0);
    }

    private boolean searchFlag(String body, long personId) {
        List<Boolean> values = JsonPath.read(body, "$[?(@.id == " + personId + ")].isCollector");
        assertThat(values).as("persona %d en el buscador", personId).hasSize(1);
        return values.get(0);
    }

    private long createPerson(String firstName, String lastName, String document) {
        return jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name, document_number) VALUES (?, ?, ?) RETURNING id",
                Long.class, firstName, lastName, document);
    }

    /** Una persona con su usuario. Con {@code passwordHash} nulo queda sin activar. Devuelve el id del usuario. */
    private long createUser(String firstName, String lastName, String email, String passwordHash, boolean active,
            String... roles) {
        long person = jdbc.queryForObject(
                "INSERT INTO people (first_name, last_name) VALUES (?, ?) RETURNING id",
                Long.class, firstName, lastName);
        long user = jdbc.queryForObject(
                "INSERT INTO users (person_id, email, password_hash, is_active) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, person, email, passwordHash, active);
        for (String role : roles) {
            jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, CAST(? AS user_role))", user, role);
        }
        return user;
    }

    private void createUserFor(long personId, String email, String role) {
        long user = jdbc.queryForObject(
                "INSERT INTO users (person_id, email, password_hash) VALUES (?, ?, ?) RETURNING id",
                Long.class, personId, email, PASSWORD_HASH);
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, CAST(? AS user_role))", user, role);
    }

    private void createMember(long personId, int number) {
        long category = jdbc.queryForObject(
                "INSERT INTO member_categories (name) VALUES ('Activo') RETURNING id", Long.class);
        jdbc.update("INSERT INTO members (person_id, member_number, member_category_id, status, joined_on) "
                + "VALUES (?, ?, ?, 'ACTIVE', DATE '2020-01-01')", personId, number, category);
    }

    private long createFinancialAccount() {
        long plan = jdbc.queryForObject(
                "INSERT INTO accounts (number_code, name, account_type) "
                        + "VALUES ('1.1.1.01.001', 'Caja', 'ASSET') RETURNING id", Long.class);
        return jdbc.queryForObject(
                "INSERT INTO financial_accounts (name, account_type, account_id) "
                        + "VALUES ('Caja sede', 'CASH', ?) RETURNING id", Long.class, plan);
    }

    /** Un pago cobrado por el usuario. Devuelve el id del pago. */
    private long createPaymentReceivedBy(long userId) {
        long financialAccount = createFinancialAccount();
        long method = jdbc.queryForObject("INSERT INTO payment_methods (name) VALUES ('Efectivo') RETURNING id",
                Long.class);
        return jdbc.queryForObject(
                "INSERT INTO payments (receipt_number, payment_method_id, financial_account_id, paid_on, "
                        + "total_amount, received_by_user_id) VALUES ('0001-00000001', ?, ?, DATE '2026-11-10', "
                        + "8500, ?) RETURNING id",
                Long.class, method, financialAccount, userId);
    }

    private Map<String, Object> userRow(long id) {
        return jdbc.queryForMap("SELECT * FROM users WHERE id = ?", id);
    }

    private long personOf(long userId) {
        return jdbc.queryForObject("SELECT person_id FROM users WHERE id = ?", Long.class, userId);
    }

    private List<String> rolesOf(long userId) {
        return jdbc.queryForList("SELECT role::text FROM user_roles WHERE user_id = ?", String.class, userId);
    }

    /** El vencimiento del enlace está a 12 horas de ahora (con unos minutos de margen). */
    private boolean linkExpiresInTwelveHours(long userId) {
        return jdbc.queryForObject("SELECT password_token_expires BETWEEN now() + INTERVAL '11 hours 50 minutes' "
                + "AND now() + INTERVAL '12 hours 10 minutes' FROM users WHERE id = ?", Boolean.class, userId);
    }

    private int pendingEmails(String to, String template) {
        return jdbc.queryForObject("SELECT count(*) FROM email_deliveries "
                + "WHERE lower(to_address) = lower(?) AND template = ? AND status = 'PENDING'",
                Integer.class, to, template);
    }

    private int userCount() {
        return jdbc.queryForObject("SELECT count(*) FROM users", Integer.class);
    }

    private int personCount() {
        return jdbc.queryForObject("SELECT count(*) FROM people", Integer.class);
    }
}
