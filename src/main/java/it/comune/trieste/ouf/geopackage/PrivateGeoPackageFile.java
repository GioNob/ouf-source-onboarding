package it.comune.trieste.ouf.geopackage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

final class PrivateGeoPackageFile {
  private PrivateGeoPackageFile() {}

  static Path create() throws IOException {
    Path directory = Path.of(System.getProperty("java.io.tmpdir"));
    var ownerOnly = PosixFilePermissions.fromString("rw-------");
    boolean posix = Files.getFileStore(directory).supportsFileAttributeView("posix");
    Path file = posix
        ? Files.createTempFile(directory, "ouf-gpkg-", ".gpkg", PosixFilePermissions.asFileAttribute(ownerOnly))
        : Files.createTempFile(directory, "ouf-gpkg-", ".gpkg");
    try {
      if (posix) {
        if (!Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS).equals(ownerOnly))
          throw new IOException("Unsafe SQLite temporary permissions");
      } else {
        var acl = Files.getFileAttributeView(file, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (acl == null) throw new IOException("Unavailable SQLite temporary ACL");
        var owner = acl.getOwner();
        acl.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
            .setPermissions(AclEntryPermission.values()).build()));
        if (acl.getAcl().stream().anyMatch(entry -> entry.type() == AclEntryType.ALLOW && !owner.equals(entry.principal())))
          throw new IOException("Unsafe SQLite temporary ACL");
      }
      if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
        throw new IOException("Unsafe SQLite temporary path");
      return file;
    } catch (IOException | RuntimeException e) {
      Files.deleteIfExists(file);
      throw e;
    }
  }
}
