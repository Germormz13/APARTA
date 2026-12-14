# Registro seguro de cuentas de APARTA

La implementación aplica la SPEC/SDD rc2 a la rama local _codex/registro-cuentas-seguro_ sobre _Bran_Piloto_G_ en el commit base _852175b_. Las cuentas aprovisionadas conservan su ingreso y sus pedidos. Las cuentas autorregistradas verifican correo, contraseña y passkey, y administran sus datos desde **Mi cuenta**.

## Manual del piloto local

Desde la raíz del proyecto, prepara una vez el registro y usa el arranque habitual. El puerto de entrada es 8080.

~~~powershell
.\infra\Activar-registro-local.ps1
.\infra\Iniciar-local.ps1
~~~

El script prepara el buzón y conserva la llave de las cuentas. Los archivos locales _compose.override.yaml_, _.env.registro.cuentas_ y _.env.registro.buzon_ quedan excluidos del repositorio. Si se restaura una instalación que ya tiene cuentas **SELF**, carga primero la llave original en _APARTA_ACCOUNT_SECRET_.

1. Abre el [acceso de APARTA](http://127.0.0.1:8080) y elige **Crear cuenta** debajo de **Iniciar sesión**. El enlace abre [localhost](http://localhost:8080/registro), el origen de la passkey. Usa un usuario, un nombre comercial y un correo ficticios.
2. En el [buzón de captura](http://127.0.0.1:8025), ingresa como **operador**. La contraseña está después de _operador:_ en el archivo local _.env.registro.buzon_. Consulta el mensaje de la cuenta de prueba. El código dura diez minutos y el reenvío está disponible después de 60 segundos.
3. Registra una contraseña de 15 a 128 caracteres y confirma la passkey mediante PIN, biometría o llave de seguridad. Guarda los diez códigos de recuperación y elige **Ir al panel**. Ya podrás preparar pedidos con tu cuenta básica.
4. Si el piloto tiene habilitada la vinculación bancaria, puedes configurar el receptor simulado desde **Mi cuenta**. La aplicación habilita la emisión de cobros cuando el receptor queda vigente.
5. Para recuperar la contraseña usa el código enviado al correo y la passkey inscrita. Para recuperar la passkey usa la contraseña y un respaldo de un uso. Después de la recuperación, vuelve a iniciar sesión. Los cambios bancarios quedan bloqueados 48 horas.

### Inicio con configuración temporal

Si la instalación ya usa un archivo de Compose personalizado, suministra _APARTA_ACCOUNT_SECRET_ y _APARTA_MAIL_OPERATOR_PASSWORD_ como variables de proceso. Usa la configuración explícita y agrega los archivos propios en _COMPOSE_FILE_ según corresponda. Las banderas bancarias se activan aquí para ensayar también la vinculación y la sustitución en un entorno desechable.

~~~powershell
$env:COMPOSE_FILE = 'compose.yaml;compose.registro.yaml'
$env:APARTA_REGISTRATION_ENABLED = 'true'
$env:APARTA_BANK_ONBOARDING_ENABLED = 'true'
$env:APARTA_BANK_CHANGES_ENABLED = 'true'
.\infra\Iniciar-local.ps1
~~~

Los bancos ficticios del piloto usan los códigos **000** y **999**. Prepara una CLABE sintética con el mismo código inicial y dígito de control válido. La titularidad requiere un dictamen del revisor y una aprobación de otra cuenta. Para una sustitución, el receptor anterior sigue vigente durante la espera de 24 horas. La interfaz muestra las fechas en hora de la Ciudad de México.

### Rol del operador de pruebas

Registra tres identidades de ensayo, una como comercio, otra como **REVIEW** y otra como **APPROVE**. En una base desechable, el administrador de pruebas asigna los dos permisos en _bank_reviewers_ usando los UUID de esas cuentas. Después de volver a entrar con passkey, cada operador ve sus casos asignados. Cuando el comercio haya enviado la solicitud, el administrador prepara una evidencia ficticia en _bank_ownership_fixtures_ para el UUID y la referencia de ese candidato. El revisor dicta titularidad con el UUID de esa evidencia y el aprobador decide con su propia passkey. Los operadores pueden reproducir esta preparación con [las pruebas de Playwright](../frontend/e2e/registro-seguro.spec.ts).

El rol **SUPPORT** consulta el estado mínimo y puede escalar una sospecha sobre un receptor vigente. La pausa requiere el dictamen de un aprobador independiente y revoca las sesiones del comercio afectado. La recuperación asistida queda pendiente de un procedimiento aprobado.

## Operación, datos y reversión

- Flyway aplica _V2__registro_seguro.sql_. Las filas anteriores reciben origen **CONFIG** y la sincronización de arranque actúa sobre ese origen. El alta genera un UUID **SELF** estable. La nueva funcionalidad sigue en el mismo JAR.
- La sesión de comercio **SELF** se abre después de verificar usuario, contraseña y passkey. El servidor valida el origen exacto, el RP ID, el propósito y el reto de un uso. Rota la sesión y el CSRF, termina por inactividad tras 15 minutos y exige acceso de nuevo al cumplir ocho horas.
- Las contraseñas **SELF** se protegen con Argon2id de 19 MiB, dos iteraciones y paralelismo uno. Los contactos y el contenido temporal de correo usan AES-GCM. Los índices, códigos de uso único y vinculaciones usan HMAC con claves derivadas por propósito.
- Los intentos se reservan con el receptor vigente dentro del bloqueo de la fila del comercio, que también usa la promoción. Las referencias históricas se conservan en los intentos. El adaptador de pago y la acreditación siguen las reglas de pedidos de APARTA.
- La auditoría de cuentas es de solo anexado. Las transiciones y los avisos se confirman en la misma transacción. Un proceso del JAR intenta entregar avisos pendientes y elimina el contenido cifrado al entregarlos, agotarse los intentos o vencer el plazo. Mailpit restringe la interfaz y su API al operador en loopback. Su SMTP permanece dentro de la red de Compose.
- Para contener un problema, pon las tres banderas en _false_ y ejecuta el mismo arranque con el archivo adicional de Compose y las mismas llaves. Los **SELF** conservan el acceso con MFA. Conserva el volumen. Antes de migrar, prepara un respaldo cifrado y valida la restauración en una base nueva. Para revertir con registros **SELF** utiliza un binario compatible con ambos orígenes o restaura en una copia y concilia los movimientos.

La dependencia de correo usa el _starter_ de Spring Boot con la versión administrada por el BOM. La imagen de Mailpit se fija por versión y digest. El alta bancaria real, la gestión de llaves externas y el correo real requieren una configuración y una decisión aprobadas para ese ambiente. [Configuración de Mailpit](https://mailpit.axllent.org/docs/configuration/http/).

## Verificación y entrega de la rama

Ejecuta la instalación, lint, pruebas y build de npm, y Maven _verify spotbugs:check_ con Java 21, Node.js 24 y una base desechable separada. Para la regresión de registro, Playwright requiere Chromium, el origen exacto de la passkey, un buzón de captura y conexión a la base desechable. La automatización define esas variables, las credenciales sintéticas y los análisis de seguridad. [README](../README.md) · [GitHub Actions](../.github/workflows/verificacion.yml).

Para repetir CP14 utiliza una instancia Docker y una base desechable dedicadas. Esto evita que las altas de otras pruebas consuman la cuota de verificación de correo. Ejecuta el siguiente comando en PowerShell con las variables sintéticas de Playwright ya cargadas.

~~~powershell
$env:APARTA_E2E_RUN_LOAD = 'true'
npm --prefix frontend run test:e2e -- registro-seguro.spec.ts --grep CP14
~~~

### Evidencia local de aceptación

El ensayo usó Windows, Docker Desktop con ocho CPU y 7.68 GiB de RAM asignados, Java 21, Node.js 24 y PostgreSQL 17. Los contenedores de APARTA escucharon en 8080, con puertos de host separados del servicio habitual.

| Casos | Comprobaciones |
| --- | --- |
| CP01–CP03 | Reserva concurrente, expiración y uso único del código, MFA desde el origen autorizado y acceso por comercio. |
| CP04–CP07 | Dictamen, independencia de aprobación, cambio de contacto, cancelación y referencia fijada al reservar. |
| CP08–CP09 | Recuperación, bloqueo, revocación, datos enmascarados, trazabilidad y reversión transaccional. |
| CP10 | Regresión de pedido, intentos, firma, acreditación única, expiración, fallo y eventos tardíos. |
| CP11 | Registro a 320 px y en escritorio, navegación con teclado, contraste y árbol de accesibilidad de Chromium. Pendiente la prueba con lector de pantalla nativo. |
| CP12 | Migración V1 a V2 y dos recreaciones en Docker con las banderas desactivadas y activadas. Se conservaron los UUID, receptores y saldos y se comprobó el acceso CONFIG y SELF. |
| CP13 | Restauración de un respaldo cifrado en otra base. Coincidieron UUID, receptores, pedidos, importes y eventos. El binario compatible arrancó con las banderas desactivadas. |
| CP14 | Perfil en Docker durante 300.6 s con diez sesiones SELF, 1,445 respuestas y p95 de 185.4 ms. Límite de 500 ms. |
| CP15 | Instalación, lint y compilación de npm, dos pruebas de frontend, 14 en Maven y ocho recorridos de Playwright. SpotBugs, npm audit, OSV sobre el SBOM de 86 componentes, Gitleaks y actionlint terminaron sin hallazgos. |

El alcance revisado de ASVS 5.0 incluye autenticación y recuperación (V6), sesión (V7), autorización (V8), criptografía (V11), manejo de secretos y configuración (V13) y auditoría (V16). Complementa la trazabilidad de requisitos, riesgos, pruebas y operación indicada en la SPEC. [OWASP ASVS 5.0](https://asvs.owasp.org/).

Las decisiones de diseño D1–D3 corresponden a Producto, Ingeniería y Seguridad y quedan disponibles para revisión humana. D4–D6 requieren aprobación antes de una integración bancaria real, tratamiento de datos reales o publicación. La revisión de accesibilidad con un lector de pantalla de escritorio y las autorizaciones de lanzamiento forman parte de la evaluación humana.
