package archfixtures.storageaccess.files;

public interface StoragePort {

  byte[] get(String environment, String key);
}
