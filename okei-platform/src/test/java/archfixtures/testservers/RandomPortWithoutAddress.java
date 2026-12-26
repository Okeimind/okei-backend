package archfixtures.testservers;

import io.github.okeimind.shared.TestEnvironments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

/** Isca: sobe o servidor sem dizer o endereço. */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
public class RandomPortWithoutAddress {}
