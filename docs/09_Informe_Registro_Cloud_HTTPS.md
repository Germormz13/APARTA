# Registro de comercios por HTTPS

Implementación de la SPEC 09, revisión 0.9-rc.1, en la rama `codex/registro-cloud-https`. La actualización de `Bran_Piloto_G` desde GitHub confirmó `d7774d2`, el mismo commit indicado en la especificación. La guía 07 rc2 y la SPEC/SDD 1.0.1-rc.1 se usaron como referencia para la continuidad del piloto.

| Ticket | Cambios |
| --- | --- |
| T1 | `AccountSettings` valida por separado captura local y cuentas HTTPS. El perfil HTTPS exige origen canónico, RP ID igual al host, sesión segura, llaves independientes, enlaces legales y una versión de aviso propia. `GET /api/config` publica las capacidades y el origen. |
| T2 | La cola cifrada de V2 usa el puerto `AccountMailSender` con adaptadores SMTP local y Resend por HTTPS. Resend recibe la misma clave `aparta/<UUID de la fila>` al reintentar. La cola conserva la caducidad, limpia el contenido al cerrar la entrega y usa `FOR UPDATE SKIP LOCKED` entre trabajadores. |
| T3 | La portada habilita **Crear cuenta** según la API. El formulario HTTPS presenta el aviso y los enlaces configurados, y navega en el mismo origen. El piloto local conserva el enlace a `localhost` y las indicaciones de Mailpit. La interfaz reutiliza la clave de idempotencia al repetir los mismos datos. |
| T4 | La verificación usa los scripts originales de Docker Desktop y los recorridos Playwright de registro, pedidos, pagos y recuperación. El valor predeterminado de la entrada local sigue siendo `127.0.0.1:8080`. |
| T5 | La pausa bloquea el inicio, la verificación, el reenvío y el cierre de altas. Los titulares existentes conservan el reingreso y la recuperación. La prueba HTTPS simula la terminación TLS, el envío por Resend y una passkey. La comprobación de reversión puede arrancar sobre una copia restaurada de PostgreSQL. |

Las migraciones `V1__aparta.sql` y `V2__registro_seguro.sql` corresponden byte a byte con la base. La provisión de arranque conserva la separación entre comercios CONFIG y SELF. El modo `disabled` del perfil HTTPS mantiene desactivados los cobros y ambas capacidades bancarias.

Las rutas ya implementadas para crear QR y consultar transacciones por QR y por receptor coinciden con la referencia oficial de pey. Las pruebas de este cambio usan respuestas simuladas. [OpenAPI de pey, versión 2026-10-20](https://docs.pey.mx/openapi.json).

Resend es el adaptador del ensayo controlado. Aplica un límite de conexión de 2 s y de solicitud de 5 s. Reintenta fallos de red, 408, 429, 5xx y el 409 documentado cuando la misma clave sigue en curso. Usa esperas de 10, 20, 40 y 80 s, aplazadas si `Retry-After` pide más tiempo, con un máximo de cinco intentos dentro del plazo de la fila. El estado `DELIVERED` refleja que el proveedor aceptó el mensaje con un identificador válido. [API de envío de Resend](https://resend.com/docs/api-reference/emails/send-email) · [Idempotencia y errores de Resend](https://resend.com/docs/dashboard/emails/idempotency-keys).

## Verificación local

La validación usa Java 21, Maven Wrapper, Node.js 24, PostgreSQL 17.12 desechable y Chromium. La copia de Compose usa los puertos de host 18080 y 18081 para convivir con el piloto habitual. Se verificó la configuración predeterminada `127.0.0.1:8080 → 8080` y que el puerto SMTP de Mailpit solo esté disponible dentro de la red de Compose.

| Verificación | Resultado |
| --- | --- |
| `npm ci`, `lint`, `test` y `build` | Correctos con el lockfile del repositorio. Dos pruebas unitarias aprobadas. |
| Maven `verify spotbugs:check` | 14 pruebas unitarias y 15 de integración aprobadas. SpotBugs terminó sin hallazgos. |
| Playwright en Docker Desktop | Ocho escenarios aprobados de pedidos, pagos simulados, registro, accesibilidad por teclado, cambios de correo y recuperación. |
| Playwright HTTPS | Un escenario integral aprobado con proxy TLS local, Resend simulado y autenticador virtual. Arrancó la instancia pausada sobre una base restaurada mediante `pg_dump` y `pg_restore` con la llave original. |
| Regresión CP12 de la guía 07 | Aprobada en un ensayo separado. Migración de una base V1 con un pedido anterior. Dos recreaciones preservaron comercios CONFIG y SELF, el receptor, los pedidos y los créditos. |
| Regresión CP14 de la guía 07 | Aprobada en otra base. Diez sesiones SELF, 1 457 respuestas en 301,9 s y p95 de 152,9 ms frente al límite de 500 ms. |
| Dependencias, secretos y workflow | `npm audit`, OSV sobre los 86 paquetes del SBOM, Gitleaks sobre el diff y `actionlint` completados sin hallazgos. |

| Caso | Comprobación |
| --- | --- |
| CP01 | Alta oculta y API de registro bloqueada tras la pausa. El comercio CONFIG inicia sesión. |
| CP02 | Rechazo de combinaciones inseguras de origen, RP ID, llaves, cookies y banderas. Validación del origen de la passkey y del tratamiento de IP detrás del proxy. |
| CP03 | Alta a 360 px por HTTPS, cookie Secure, HttpOnly y SameSite=Lax, rotación de sesión, diez respaldos, acceso al panel y segundo acceso con passkey. |
| CP04 | Pruebas HTTP de timeout, 408, 429, 5xx, 401, redirección e idempotencia. Cola real de PostgreSQL con dos trabajadores, reintentos y repetición después de revertir el commit de una aceptación. |
| CP05 | Caducidad a 10 min, reenvío tras 60 s, invalidación del código anterior, cinco intentos y cuotas de destinatario e IP. |
| CP06 | Docker Desktop, captura Mailpit autenticada y recorrido desde la portada local. |
| CP07 | Solicitudes concurrentes con la misma clave y datos devuelven el mismo flujo. La misma clave con otros datos devuelve 409. |
| CP08 | Recuperación con los factores existentes, revocación de sesión y acceso ajeno a pedidos denegado. |
| CP09 | Reinicio con el registro pausado. Persisten SELF, CONFIG y el pedido. La recuperación sigue disponible. |
| CP10 | Fallos, vencimientos, duplicados y pagos tardíos con el proveedor simulado. Se comprueban la acreditación única y la auditoría. |

### Repetir los ensayos

```powershell
npm --prefix frontend ci
npm --prefix frontend run lint
npm --prefix frontend test
npm --prefix frontend run build
.\backend\mvnw.cmd -B -ntp -f backend\pom.xml verify spotbugs:check
```

Configura `APARTA_TEST_DB_URL`, `APARTA_TEST_DB_USER` y `APARTA_TEST_DB_PASSWORD` para PostgreSQL 17 desechable. Para el recorrido local prepara Chromium y las variables `APARTA_E2E_ORIGIN`, `APARTA_E2E_MAIL_ORIGIN`, `APARTA_MAIL_OPERATOR_PASSWORD`, `APARTA_E2E_DB`, `APARTA_TEST_PASSWORD` y `APARTA_TEST_PASSWORD_2`. Arranca una copia aislada con `infra/Activar-registro-local.ps1` e `infra/Iniciar-local.ps1` y ejecuta `npm --prefix frontend run test:e2e -- aparta.spec.ts registro-seguro.spec.ts`. [Guía 07 rc2](07_Registro_Seguro_rc2.md).

Para el laboratorio HTTPS, crea otra base desechable llamada `aparta_cloud_e2e` en PostgreSQL 17 local con usuario `aparta`. Activa `APARTA_CLOUD_E2E=true` y configura `APARTA_CLOUD_E2E_DB` con su URL JDBC por loopback. Usa `APARTA_CLOUD_E2E_DB_PASSWORD` si la base pide contraseña, `APARTA_OPENSSL` si OpenSSL está fuera del PATH y `APARTA_BROWSER_PATH` si usas un Chromium ya instalado. `APARTA_CLOUD_E2E_PG_CONTAINER` identifica el contenedor desechable para que la prueba arranque tras una restauración con `pg_dump` y `pg_restore`. El certificado, las llaves, la passkey y los correos del laboratorio se generan para el ensayo.

```powershell
.\backend\mvnw.cmd -B -ntp -f backend\pom.xml dependency:build-classpath -DincludeScope=test "-Dmdep.outputFile=target/cloud-e2e-classpath.txt"
npm --prefix frontend run test:e2e -- registro-cloud.spec.ts
```

La segunda secuencia usa las clases y los recursos producidos por el build y `verify`. El workflow de verificación ejecuta las dos suites con bases separadas.

## Variables para Render

| Variable | Valor esperado |
| --- | --- |
| `APARTA_MODE` | `disabled`. Debe coincidir con el modo ya persistido en `aparta_environment`. |
| `APARTA_REGISTRATION_ENABLED` | `false` al preparar o pausar la versión. `true` abre las altas en el piloto autorizado. Retira la grafía `APARTA_REGISTRATION_ENABLE` de la exportación anterior al revisar la configuración. |
| `APARTA_BANK_ONBOARDING_ENABLED`, `APARTA_BANK_CHANGES_ENABLED` | `false`. Las dos se validan también cuando el registro está pausado. |
| `APP_BASE_URL`, `APARTA_ORIGIN` | El mismo origen HTTPS canónico, sin ruta, barra final, parámetros, fragmento ni credenciales. Usa el dominio definitivo y omite el puerto HTTPS predeterminado. |
| `APARTA_RP_ID` | El host exacto de ese origen, sin puerto, esquema, comodines ni dominio padre. |
| `APP_BIND_ADDRESS`, `PORT` | Bind `0.0.0.0` en el contenedor. Render aporta `PORT`. |
| `SESSION_COOKIE_SECURE`, `SESSION_SECRET` | `true` y una llave de sesión con un mínimo de 32 bytes codificados en Base64. |
| `APARTA_ACCOUNT_SECRET` | Llave independiente de la de sesión, con un mínimo de 32 bytes codificados en Base64. Conserva la llave original al restaurar cuentas o recrear la aplicación. |
| `APARTA_MAIL_MODE` | `resend` con cuentas HTTPS. `capture` corresponde al piloto SMTP aislado. `disabled` corresponde a un ambiente sin cuentas SELF habilitadas. |
| `APARTA_MAIL_FROM`, `RESEND_API_KEY` | Dirección fija en un dominio verificado y clave de servidor con permiso exclusivo de envío. Mantén el remitente mientras haya mensajes pendientes para preservar el cuerpo de los reintentos. |
| `APARTA_ACCOUNT_NOTICE_VERSION` | Identificador de aviso HTTPS vigente de hasta 40 caracteres. Cambia la versión cuando cambie el aviso que se acepta. |
| `APARTA_PRIVACY_URL`, `APARTA_TERMS_URL` | Enlaces HTTPS aprobados. El aviso incluye la finalidad del correo, el proveedor y el canal de privacidad. |
| `APARTA_TRUSTED_PROXY_CIDRS` | Lista separada por comas de IP o CIDR de ingreso verificado. Si queda vacía, el servidor atribuye las cuotas al par TCP. |
| `DATABASE_URL`, `DATABASE_USER`, `DATABASE_PASSWORD` | Conexión PostgreSQL del entorno, conservada en el gestor de secretos. Usa una base independiente para ensayos. |
| `APARTA_MERCHANTS_JSON` | Conserva la provisión y los UUID de los comercios CONFIG. |
| `APARTA_PAY_SECONDS` | Conserva el valor vigente de `600` segundos. |

Las cuotas solo toman `CF-Connecting-IP` si el par TCP pertenece al ingreso configurado. Una llamada de red privada puede llegar sin pasar por Cloudflare. Antes de abrir el piloto, verifica la ruta pública y los pares de ingreso desde la configuración de Render, excluye los llamadores privados y comprueba las cuotas desde dos IP de prueba. [TLS y puertos de Render](https://render.com/docs/web-services) · [Validación de IP en Render](https://render.com/articles/host-pocketbase-on-render#client-ip-when-pocketbase-is-a-private-service).

## Despliegue y reversión

1. Registra el SHA revisado y la autorización de Render. Valida el dominio definitivo, el aviso y el canal de privacidad. Verifica SPF y DKIM y aprueba el envío a buzones de prueba controlados antes de usar una clave externa. [Dominios de Resend](https://resend.com/docs/dashboard/domains/introduction).
2. Conserva la imagen anterior, la configuración y las llaves en su gestor. Genera un respaldo cifrado de PostgreSQL y valida su restauración en una base nueva. Comprueba UUID y conteos de CONFIG, SELF, pedidos, intentos, créditos y auditoría.
3. Lanza la imagen de `infra/Dockerfile` en el entorno HTTPS autorizado con el registro pausado. Comprueba que `GET /actuator/health` devuelve 200 y `UP`. En `GET /api/config` espera `registration=false`, `secureAccounts=true`, el origen configurado y las dos capacidades bancarias en `false`. Comprueba el acceso CONFIG y el reingreso SELF si ya hay cuentas.
4. Abre el registro cambiando `APARTA_REGISTRATION_ENABLED=true` en el piloto autorizado. Prueba alta, código de un uso, passkey, segundo inicio y recuperación. Vigila el estado de salud, errores terminales de correo y filas pendientes de más de dos minutos. La bitácora de correo usa el UUID de la fila, el contador y la categoría de error.
5. Para revertir la apertura, vuelve a `APARTA_REGISTRATION_ENABLED=false` y espera a que terminen las instancias con la bandera anterior. Conserva el mismo origen, las llaves, la configuración SMTP o Resend del entorno y la base. Comprueba que los enlaces y las API de alta quedan cerrados y que CONFIG y SELF pueden iniciar sesión y que SELF puede recuperar el acceso.
6. Para revertir el binario cuando ya hay cuentas HTTPS, usa esta versión pausada o una compilación compatible con V2, los dos orígenes de comercio y las passkeys del dominio. El binario `d7774d2` admite cuentas en aislamiento local. Si necesitas restaurar, arranca en una copia y concilia pedidos, importes, créditos y eventos desde el respaldo antes del cambio de servicio. Flyway debe validar V1 y V2.

Puedes consultar el estado agregado de la cola desde la consola de PostgreSQL del servicio.

```sql
SELECT status, count(*)
FROM account_outbox
WHERE (status = 'PENDING' AND created_at < now() - interval '2 minutes')
   OR (status = 'FAILED' AND created_at >= now() - interval '1 hour')
GROUP BY status;
```

La entrega local deja para la revisión humana el dominio, el aviso aprobado, las credenciales de envío, los pares de ingreso y la liberación de Render. El workflow quedó validado con `actionlint`. La ejecución en GitHub Actions corresponde a la revisión de una rama publicada con autorización.
