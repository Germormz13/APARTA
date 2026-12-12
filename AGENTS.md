# APARTA

- Trabaja dentro de este repositorio. La referencia de producto es APARTA_SPEC_SDD_Aprovada.pdf, revisión 1.0.1-rc.1. Los documentos de Word en docs registran las decisiones de esta versión y sus pendientes de liberación.
- Usa Java 21, el Maven Wrapper, Node.js 24 y el archivo de bloqueo de npm. Conserva los módulos por capacidad y el contrato del proveedor detrás de PaymentProvider.
- Usa datos sintéticos y una base de integración desechable. Verifica el frontend con lint, test y build. Verifica el backend con Maven verify y spotbugs:check.
- Los cambios de esquema se agregan como migraciones nuevas después de publicar una versión. Las transiciones monetarias preservan la acreditación única, los eventos y la auditoría.
- Obtén autorización expresa para publicar la demo o realizar un pago real. Verifica las operaciones externas contra el OpenAPI oficial de pey.
