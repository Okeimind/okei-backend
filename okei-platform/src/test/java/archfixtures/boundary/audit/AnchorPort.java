package archfixtures.boundary.audit;

public interface AnchorPort {

  void publish(String checkpoint);
}
