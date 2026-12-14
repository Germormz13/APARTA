# APARTA

Gestión de pedidos, anticipos y liquidaciones para emprendedores. El comercio comparte un enlace con el cliente y consulta el saldo conforme se acreditan los pagos.

## Prueba local en Windows

Inicia Docker Desktop con contenedores Linux. En la terminal de Visual Studio Code, desde la raíz del proyecto, ejecuta el script:

~~~powershell
.\infra\Iniciar-local.ps1
~~~

Abre [APARTA local](http://127.0.0.1:8080). Los usuarios sintéticos son mariana y alex. El script crea las contraseñas en el archivo .env local si aún no existe. El cliente verá la opción **Simular pago**. Compose conserva los pedidos en un volumen al detener la aplicación con `docker compose down`.

Para mostrar **Crear cuenta** en la portada local, ejecuta una vez estos comandos con Docker Desktop abierto. Los siguientes arranques conservan la configuración del registro. [Manual del piloto de registro seguro](docs/07_Registro_Seguro_rc2.md).

~~~powershell
.\infra\Activar-registro-local.ps1
.\infra\Iniciar-local.ps1
~~~

## Compilar y verificar

Usa Java 21, Node.js 24 con npm y PostgreSQL 17. Configura APARTA_TEST_DB_URL, APARTA_TEST_DB_USER y APARTA_TEST_DB_PASSWORD para una base de integración desechable antes de ejecutar Maven verify. El Manual de despliegue también describe el inicio con Java y PostgreSQL nativos.

~~~powershell
npm --prefix frontend ci
npm --prefix frontend run lint
npm --prefix frontend test
npm --prefix frontend run build
.\backend\mvnw.cmd -B -ntp -f backend\pom.xml verify spotbugs:check
~~~

El JAR queda en backend/target. Para Playwright, inicia el JAR en modo local, suministra las dos contraseñas sintéticas e instala Chromium con `npx playwright install chromium` desde frontend. Ejecuta `npm --prefix frontend run test:e2e`. El flujo de GitHub Actions crea su propio ambiente de verificación.

## Documentos en Word

- [Manual de usuario](docs/01_Manual_de_usuario.docx)
- [Documentación técnica](docs/02_Documentacion_tecnica.docx)
- [Manual de despliegue](docs/03_Manual_de_despliegue.docx)
- [Guía de GitHub y pruebas controladas](docs/04_Guia_GitHub_y_pruebas_controladas.docx)
- [Informe de pruebas y trazabilidad](docs/05_Informe_de_pruebas_y_trazabilidad.docx)
- [Control de liberación y operación](docs/06_Control_de_liberacion_y_operacion.docx)

## Integración CoDi

El modo pey usa el QR de importe fijo con una cuenta receptora explícita. Las notificaciones firmadas o una conciliación oficial acreditan el pago. El modo predeterminado es disabled. El entorno local únicamente confirma pagos sintéticos. El uso real requiere habilitación de la cuenta, revisión de condiciones y la prueba productiva autorizada descrita en el informe.
