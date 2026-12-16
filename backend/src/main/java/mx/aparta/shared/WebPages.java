package mx.aparta.shared;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class WebPages {
    @GetMapping({"/nuevo", "/historial", "/pedidos/{id}", "/p", "/registro", "/acceso-seguro", "/recuperar", "/cuenta"})
    String spa() {
        return "forward:/index.html";
    }
}
