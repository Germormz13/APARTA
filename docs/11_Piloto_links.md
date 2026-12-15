# Piloto de registro y Links de Pago

La revisión aprobada para desarrollo y pruebas es la [SPEC 11, 1.1.0-rc.1](APARTA_11_SPEC_Piloto_Unificado.docx). El SHA-256 del adjunto original es `bd81ad70fcb60691aed565cd4cf879c5a250d825e86ed99c45d9392b61c23439`. La rama parte de `7edfeb3ca42f07dd5bc1ae27457616968613548d308d15aff4768972c0e828f5`. El manual 12 aporta la secuencia operativa. La autorización registrada el 15 de diciembre de 2026 cubre código y laboratorio. La aprobación de publicación, correo externo, presupuesto y pagos corresponde al titular.

## Decisiones de arquitectura

**A1. Aislamiento del registro.** En la base, `AccountSettings.requireCloud` exigía `disabled` para Resend. Ahora admite el perfil HTTPS en `pey` y conserva las validaciones de origen, RP ID, cookies, llaves independientes y banderas bancarias apagadas. `Merchants.run` fija el modo inicial en PostgreSQL y rechaza el arranque si el modo difiere. Aprovisiona solo CONFIG. SELF conserva su UUID y su acceso con passkey. Crear una base nueva para el piloto y dejar el registro existente en su servicio y dominio. Si más adelante se propone una transición, restaurar primero una copia con las salidas externas aisladas, la llave original `APARTA_ACCOUNT_SECRET`, el mismo origen y RP ID. Verificar reingreso, recuperación, pedidos, créditos, auditoría y conteos antes de decidir.

**A2. Permisos y pausa.** `APARTA_PAYMENTS_ISSUANCE_ENABLED` admite literalmente `true` y `false`, con valor inicial `false`. La política del servidor comprueba origen CONFIG y propiedad bajo los bloqueos del comercio y del pedido. Una repetición autorizada con el mismo contenido recupera la reserva incluso durante la pausa. La página pública y los procesos de recepción y conciliación siguen operando. Conservar la credencial, el secreto de firma, la vinculación verificada y el modo de la base al pausar.

**A3. Receptor de una credencial.** El POST de creación carece de un selector de cuenta. La consulta de transacciones por cuenta bancaria documenta QR y notificación CoDi. Para habilitar un CONFIG, Operación debe obtener evidencia de pey del destino efectivo de los Links de Pago de esa credencial. Registrar el soporte fuera del repositorio y configurar `PEY_VERIFIED_RECEIVER_BINDING=<PEY_API_KEY_ID>/<ULID-cuenta>`. Esta variable adicional hace explícita la aprobación. El ULID debe coincidir con `bankAccount` del CONFIG. La mera consulta de una cuenta activa es insuficiente para establecer su destino efectivo. Mantener un solo comercio por receptor. Para acreditar, el adaptador exige además la transacción liquidada en el listado de esa credencial. Una rotación requiere conciliar los intentos anteriores con su credencial fijada.

**A4. Reserva y evidencia.** El contrato oficial verificado identifica la versión `2026-10-20`, SHA-256 `568e0255f334cbf8e4830324b2301e7c0d37158d90cf3a7bb8d839dd0f345c5a`. El POST utiliza pesos decimales exactos, la referencia UUID del intento, dos retornos HTTPS de APARTA, propina desactivada y pago único. Se aceptan el ULID y la URL canónica de checkout coincidente. Antes de compartir, el GET verifica referencia, retornos, importe, opciones y que el enlace pendiente ofrezca CODI. En la liquidación importan el medio efectivamente utilizado y el importe base. Las comisiones quedan fuera del crédito. La consulta por credencial inspecciona hasta cinco páginas. Si la transacción queda fuera de esa ventana, el caso requiere revisión. [OpenAPI de pey](https://docs.pey.mx/openapi.json) · [Evento del Link de Pago](https://docs.pey.mx/docs/webhooks/payment-link/status-update/).

**A5. Recuperación.** V3 añade la URL de checkout, el contenido monetario solicitado, el ID de la credencial, el control de lecturas y la bandeja de notificaciones. Reutiliza los índices únicos de V1 para etapa abierta, transacción, intento y evento. El webhook valida el cuerpo original y persiste únicamente correlación, huella e identificadores. Tras una caída, vence la reserva del trabajador y otro puede continuar. Un evento firmado localiza el intento por UUID incluso si se perdió la respuesta del POST. Solo una lectura verificada permite fijar el ULID. Si nunca se recibió una URL válida, el intento sigue disponible para conciliación y no ofrece un checkout reconstruido. Un enlace pendiente con vigencia local terminada bloquea nuevas emisiones de la misma etapa. Un pago tardío exige revisión. El contrato consultado no garantiza revocación externa.

## Operación del laboratorio y del piloto

1. Usar PostgreSQL 17 nuevo. Conservar los parámetros del registro HTTPS de la [guía 09](09_Informe_Registro_Cloud_HTTPS.md). En Render la imagen usa `infra/Dockerfile`, un host exclusivo, TLS y autodespliegue desactivado. La comprobación privada de salud es `/actuator/health`. El despliegue queda pendiente de autorización.
2. Para el perfil HTTPS usar `APARTA_MODE=pey`, correo Resend en backend y las dos capacidades bancarias en `false`. La apertura de registro se controla exclusivamente mediante `APARTA_REGISTRATION_ENABLED`. En laboratorio, el adaptador de correo apunta al doble HTTP de loopback o a Mailpit en el perfil local.
3. Usar el gestor de secretos para la credencial de pey, el secreto de firma y las llaves de sesión, cuentas y Resend. Mantener `PEY_API_KEY_ID`, límites inclusivos en centavos, correspondencia del receptor y evidencia de CoDi en el expediente de Operación. Ante dudas sobre el destino, dejar la emisión apagada.
4. Para simular emisión en Compose, configurar explícitamente `APARTA_PAYMENTS_ISSUANCE_ENABLED=true` en el entorno local con el proveedor sintético y un CONFIG. Las cuentas SELF pueden crear pedidos. Toda emisión SELF se rechaza, incluso con un receptor histórico.
5. Para pausar, poner la bandera en `false` en todas las instancias y esperar a que termine el relevo. Contrastar nueva solicitud, repetición idempotente, webhook firmado y conciliación desde el pedido. Una reserva ya enviada puede completarse. Conservar PostgreSQL y las llaves.
6. Revisar intentos `INCIERTO`, `REVISION`, `review_required` y notificaciones con `outcome='REVISION'` o `next_read` atrasado. Ante un timeout conservar UUID y hora, cotejar portal, GET del enlace y detalle de la transacción. Durante la pausa continúan las lecturas. Se espacian los fallos transitorios y se escalan al quinto fallo. Un operador asigna los casos pendientes y registra el dictamen. Evitar reemitir, alterar el libro o cambiar el modo para resolver una discrepancia. Si falta evidencia firmada para identificar un intento sin ULID, solicitar reentrega al proveedor.
7. Para revertir, usar una compilación compatible con V3 y las passkeys del dominio. Verificar la restauración primero en una copia aislada. El binario QR anterior interpreta otro contrato de eventos. El piloto arranca en una base nueva y no importa intentos QR previos.

## Riesgos, controles y aceptación

| Riesgo | Control elegido | Responsable y evidencia |
| --- | --- | --- |
| Suplantación, acceso entre comercios | Sesión, CSRF, autorización con origen y propietario en el servidor, cuotas por actor | Seguridad. WSTG 4.2 ATHN, SESS y ATHZ. Recorridos HTTPS y PaymentFlowIT |
| Enlace malicioso o receptor distinto | Retornos propios, URL canónica, TLS sin redirecciones, vinculación por credencial y validación oficial | Operación valida el destino. QA usa respuestas sintéticas adversas en PeyProviderTest |
| Duplicado, importe incorrecto o pago tardío | Firma y ventana de cinco minutos, comprobación independiente, bloqueos y restricciones únicas | Backend. WSTG BUSL e INPV. PaymentLinkIT y PaymentFlowIT |
| Caída tras POST o antes del acuse | Reserva confirmada antes de HTTP, bandeja duradera, reintento acotado de GET, revisión | Operación vigila antigüedad y asigna investigación. PaymentLinkIT |
| Divulgación o pérdida de cuentas | Cifrado y llaves por propósito, datos mínimos, dominio estable y ensayo de restauración | Operación y Seguridad. Registro HTTPS con autenticador virtual y Resend simulado |

ASVS 5.0.0 nivel 2 es el objetivo de verificación para sesiones, autorización, configuración, validación y auditoría. Los casos de caja negra y gris se organizan con WSTG 4.2. La revisión independiente de cobertura y los riesgos residuales corresponden a Seguridad. [ASVS 5.0.0](https://asvs.owasp.org/downloads/) · [WSTG 4.2](https://owasp.org/www-project-web-security-testing-guide/v42/).

ISO/IEC 27001:2022 orienta la identificación, asignación y aceptación de riesgos. ISO/IEC 27002:2022 orienta los controles de acceso, configuración, registros y recuperación. [ISO/IEC 27001](https://www.iso.org/standard/27001) · [ISO/IEC 27002](https://www.iso.org/standard/75652.html).

- **NMX-I-27001-NYCE-2015.** El catálogo mexicano la identifica como vigente. Se usa como referencia de requisitos de gestión. El responsable del piloto debe determinar el alcance organizacional y contractual antes de la operación externa. [Catálogo de la Secretaría de Economía](https://platiica.economia.gob.mx/normalizacion/NMX-I-27001-NYCE-2015/).
- **NMX-I-27002-NYCE-2015.** El catálogo la identifica como vigente. Se usa como referencia para seleccionar buenas prácticas de seguridad. Documentar controles aplicables y exclusiones según el entorno y los contratos aprobados. [Catálogo de la Secretaría de Economía](https://platiica.economia.gob.mx/normalizacion/nmx-i-27002-nyce-2015/).

La matriz de requisitos relaciona arquitectura, configuración, prueba y aceptación siguiendo SWEBOK v4.0a. ISO 9001:2026 orienta el registro de defectos, su corrección y la repetición del ensayo. El expediente cubre una implementación técnica en laboratorio. Una liberación requiere revisión del SHA, aprobación de QA y Seguridad, aviso legal, retención acordada y autorización específica para cada operación externa. [SWEBOK](https://www.computer.org/education/bodies-of-knowledge/software-engineering) · [ISO 9001:2026](https://www.iso.org/standard/9001).

## Matriz de requisitos y pruebas

| RF y aceptación | Archivos o módulos | Prueba y observación |
| --- | --- | --- |
| RF1 / C1. Registro y permisos | `identity/AccountSettings`, `Merchants`, `IssuancePolicy`, `SessionApi`, `shared/AppConfig` | `AccountSettingsTest` cubre emisión abierta y pausada, SELF y CONFIG con receptor distinto. `registro-cloud.spec.ts` completa alta, segundo acceso y recuperación con passkey en HTTPS. El POST de SELF recibe 403 y el de un CONFIG ajeno al pedido recibe 404. |
| RF2 / C2. Reserva por etapa | `payments/PaymentTransactions`, `PaymentStore`, `PaymentProvider`, `provider/PeyProvider`, migración V3 | `PaymentFlowIT` ejecuta seis solicitudes concurrentes con una clave. `PeyProviderTest` contrasta importe fraccionario, opciones y URL con HTTP de loopback. El E2E HTTPS confirma un solo POST al repetir y después de restaurar. |
| RF3 / C3. Compartir y volver | `frontend/src/orders.tsx`, `merchant.tsx`, `api.ts`, `public-payment.tsx`, `payments/Payments` | `aparta.spec.ts` ejecuta Copiar enlace y contrasta el argumento de Web Share y el href codificado de WhatsApp. La cancelación nativa se simula en Chromium. `registro-cloud.spec.ts` verifica monto, referencia y checkout, oculta el concepto privado y conserva el estado pendiente al manipular el retorno. |
| RF4 / C4. Evidencia y crédito | `provider/PeyNotificationVerifier`, `PeyProvider`, `payments/LinkInbox`, `PaymentTransactions` | `PeyWebhookTest` rechaza firma ausente, antigüedad e ID de llave incorrecto. `PeyProviderTest` rechaza otro receptor, importe, propina, moneda, estado, tipo, medio y vínculo. `PaymentLinkIT` sincroniza dos trabajadores y una conciliación sobre un pedido de 50 000 centavos. Quedan un crédito de 15 000, un asiento de acreditación y un saldo de 35 000. El fallo inducido antes del commit deja ingreso cero y permite repetir. |
| RF5 / C5. Pausa y recuperación | `payments/LinkInbox`, `PaymentTransactions`, `PaymentStore`, `identity/IssuancePolicy`, V3 | `PaymentLinkIT` pierde la respuesta de creación, bloquea otro intento y recupera el ULID solo tras consultar. El recorrido HTTPS original y el restaurado usan adaptadores de loopback y conservan el dominio y la llave de cuentas. En pausa, la entrega duplicada obtiene 204 y la solicitud nueva de saldo recibe 503. |

## Evidencia local del 15 de diciembre de 2026

La base de referencia completó 14 pruebas unitarias Java, 15 de integración, SpotBugs, las dos pruebas unitarias de frontend, lint y build. En la implementación, Java 21.0.13.1 y Maven Wrapper completaron 15 pruebas unitarias y 16 de integración con PostgreSQL 17.12. Surefire y Failsafe reportaron cero fallos, errores y omisiones. SpotBugs reportó cero hallazgos. Node 24.24.0 completó `npm ci` con el lockfile, lint, dos pruebas unitarias y build.

Playwright completó ocho recorridos ordinarios locales, incluidos 360 px, copia, cancelación de Web Share, código de correo, passkeys, pagos sintéticos y restricciones bancarias. Completó también un recorrido HTTPS a través del adaptador real de Links de Pago dirigido a un servidor HTTP de loopback. El receptor, las transacciones y los correos fueron sintéticos.

Para repetir, usar bases desechables separadas para Maven, registro local y `aparta_cloud_e2e`. El workflow prepara el classpath Java y las variables de los recorridos. Los informes JUnit se producen en `backend/target/surefire-reports` y `backend/target/failsafe-reports`. La compilación genera el SBOM y el informe estático en `backend/target`. Para activar el perfil adicional del anexo B, usar la restauración del contenedor de pruebas y `APARTA_E2E_LINK_LOAD=true`. La prueba solo dirige sus reentregas al puerto de loopback de la instancia creada por Playwright.

~~~powershell
npm --prefix frontend ci
npm --prefix frontend run lint
npm --prefix frontend test
npm --prefix frontend run build
.\backend\mvnw.cmd -B -ntp -f backend\pom.xml verify spotbugs:check
npm --prefix frontend run test:e2e -- aparta.spec.ts registro-seguro.spec.ts
.\backend\mvnw.cmd -B -ntp -f backend\pom.xml dependency:build-classpath "-Dmdep.outputFile=target/cloud-e2e-classpath.txt"
npm --prefix frontend run test:e2e -- registro-cloud.spec.ts
git diff --check origin/Bran_Piloto_G...HEAD
~~~

**Registro de defectos de ensayo.** Durante la implementación se corrigió el uso de un método JSON inexistente detectado al compilar las pruebas. La primera pasada del navegador alcanzó el timeout del primer login y detectó una carrera entre la navegación del logout y el reingreso. Se esperó la portada de acceso antes de reingresar y se amplió la espera del primer login. El caso local de reversión de auditoría pasó al repetir la suite. El ensayo de Windows usó una copia aislada del JAR al ejecutar navegador y Maven para evitar el bloqueo del empaquetado. Para cerrar los cinco avisos iniciales de SpotBugs se limitó la excepción de cabeceras al método verificador de firma, se retiró el identificador del mensaje de alerta y se trasladó la comparación de la huella a PostgreSQL. La repetición de SpotBugs quedó limpia. El error de compilación y el bloqueo del JAR impidieron verificar esas dos pasadas. Se cerraron al repetir los comandos completos.

El ensayo CP12 aplicó V2 y V3 sobre una base V1 con un pedido sintético y pasó dos recreaciones. CP14 completó 1 473 lecturas con diez sesiones SELF en 300,2 s y p95 de 54,2 ms. El perfil de reentregas del anexo B recibió 540 acuses. Los p95 a 1, 3 y 5 solicitudes por segundo fueron 66,5, 39,0 y 28,2 ms. Los 270 mensajes únicos terminaron procesados. El drenaje tomó 24,0 s y el libro conservó un solo crédito.
