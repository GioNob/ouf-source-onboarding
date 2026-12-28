package it.comune.trieste.ouf.onboarding.application.xlsx;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.ExcelTables;
import it.comune.trieste.ouf.onboarding.application.ExcelTables.*;
import it.comune.trieste.ouf.onboarding.application.ManagedFileContentInspector;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.*;
import java.net.SocketPermission;
import java.security.Permission;
import java.util.*;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.hssf.record.*;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.poifs.filesystem.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.*;

/** Entry point only for the disposable Java 21 process. No Spring context, writable scratch or office runtime. */
public final class ExcelWorker {
  private ExcelWorker() {}

  @SuppressWarnings("removal")
  static final class Restrictions extends SecurityManager {
    @Override public void checkPermission(Permission permission) {
      if (permission instanceof SocketPermission ||
          permission instanceof FilePermission && !permission.getActions().equals("read") ||
          permission instanceof RuntimePermission && permission.getName().equals("setSecurityManager"))
        throw new SecurityException();
    }
  }

  @SuppressWarnings("removal")
  public static void main(String[] args) throws IOException {
    var output = new DataOutputStream(System.out);
    System.setOut(new PrintStream(OutputStream.nullOutputStream()));
    System.setSecurityManager(new Restrictions());
    var json = new ObjectMapper();
    var input = new DataInputStream(System.in);
    byte[] metadata;
    byte[] table;
    try {
      var request = json.readValue(input.readUTF(),Request.class);
      byte[] original = input.readNBytes(ManagedFileContentInspector.MAX_BYTES+1);
      if (original.length > ManagedFileContentInspector.MAX_BYTES) throw Failure.LIMIT.error();
      try (var book = open(original,request)) {
        var reader = new ExcelSheet(request,book);
        metadata = json.writeValueAsBytes(reader.read(original));
        table = reader.bytes();
        if (metadata.length > ExcelTables.MAX_METADATA) throw Failure.LIMIT.error();
      }
    } catch (EncryptedDocumentException encrypted) {
      output.writeUTF(Failure.PROTECTED.name());
      output.flush();
      return;
    } catch (DomainFailure known) {
      String code = known.code();
      output.writeUTF(code.startsWith("ONB_EXCEL_") ? code.substring("ONB_EXCEL_".length())
          : code.equals("ONB_FILE_LIMIT_EXCEEDED") ? Failure.LIMIT.name() : Failure.INVALID.name());
      output.flush();
      return;
    } catch (Exception malformed) {
      output.writeUTF(Failure.INVALID.name());
      output.flush();
      return;
    }
    output.writeUTF("OK");
    output.writeInt(metadata.length);
    output.write(metadata);
    output.writeInt(table.length);
    output.write(table);
    output.flush();
  }

  private static Workbook open(byte[] bytes, Request request) throws IOException {
    var limits = request.limits();
    var magic = FileMagic.valueOf(bytes);
    if (magic == FileMagic.OLE2) {
      try (var fs = new POIFSFileSystem(new ByteArrayInputStream(bytes))) {
        var root = fs.getRoot();
        if (root.hasEntry("EncryptedPackage") || root.hasEntry("EncryptionInfo")) throw Failure.PROTECTED.error();
        if (!"xls".equals(request.format())) throw Failure.INVALID.error();
        // BIFF8 and ordinary summary streams only. No VBA storage, linked or embedded packages.
        if (root.getEntryCount() > limits.maxEntries()) throw Failure.LIMIT.error();
        long size = 0;
        for (var entry : root) {
          if (!(entry instanceof DocumentEntry doc) || !Set.of("Workbook","\005SummaryInformation",
              "\005DocumentSummaryInformation","\001CompObj").contains(entry.getName())) throw Failure.ACTIVE.error();
          size += doc.getSize();
          if (doc.getSize() < 0 || doc.getSize() > limits.maxEntryBytes() || size > Math.min(bytes.length,limits.maxUncompressedBytes()))
            throw Failure.LIMIT.error();
        }
        try (var stream = root.createDocumentInputStream("Workbook")) {
          inspectBiff(stream,limits);
        }
        var book = new HSSFWorkbook(root,false);
        if (book.isWriteProtected()) throw Failure.PROTECTED.error();
        for (var record : book.getInternalWorkbook().getRecords()) {
          if (record instanceof NameRecord name && (name.isMacro() || name.isCommandName() || name.isFunctionName()))
            throw Failure.ACTIVE.error();
        }
        return book;
      }
    }
    if (magic != FileMagic.OOXML || !"xlsx".equals(request.format())) throw Failure.INVALID.error();
    ZipSecureFile.setMaxEntrySize(limits.maxEntryBytes());
    ZipSecureFile.setMinInflateRatio(limits.minInflateRatio());
    ZipSecureFile.setMaxFileCount(limits.maxEntries());
    XlsxArchive.verify(bytes,limits,true);
    var book = new XSSFWorkbook(new ByteArrayInputStream(bytes));
    if (book.getCTWorkbook().isSetWorkbookProtection()) throw Failure.PROTECTED.error();
    if (book.isMacroEnabled() || !book.getExternalLinksTable().isEmpty()) throw Failure.ACTIVE.error();
    return book;
  }

  /** Inspect raw BIFF flags before HSSF can try a default password or discard unknown record types. */
  private static void inspectBiff(InputStream in, XlsxArchive.Limits limits) {
    var records = new RecordInputStream(in);
    int sheets = 0, cells = 0;
    while (records.hasNextRecord()) {
      records.nextRecord();
      switch (records.getSid()) {
        case NumberRecord.sid, RKRecord.sid, LabelSSTRecord.sid, LabelRecord.sid, BoolErrRecord.sid,
            BlankRecord.sid, FormulaRecord.sid -> cells++;
        case MulRKRecord.sid -> cells += Math.max(0,records.remaining()-6)/6;
        case MulBlankRecord.sid -> cells += Math.max(0,records.remaining()-6)/2;
        case FilePassRecord.sid, WriteProtectRecord.sid -> throw Failure.PROTECTED.error();
        case ProtectRecord.sid -> {
          if (records.readUShort() != 0) throw Failure.PROTECTED.error();
        }
        case BOFRecord.sid -> {
          if (records.readUShort() != 0x0600) throw Failure.INVALID.error();
          int type = records.readUShort();
          if (type != BOFRecord.TYPE_WORKBOOK && type != BOFRecord.TYPE_WORKSHEET && type != BOFRecord.TYPE_CHART)
            throw Failure.ACTIVE.error();
        }
        case BoundSheetRecord.sid -> {
          if (++sheets > limits.maxSheets()) throw Failure.LIMIT.error();
          records.readInt();
          records.readUByte();
          if (records.readUByte() != 0) throw Failure.ACTIVE.error();
        }
        case SupBookRecord.sid -> {
          if (!new SupBookRecord(records).isInternalReferences()) throw Failure.ACTIVE.error();
        }
        case 0x00d3, 0x01b8, 0x01ad, 0x01b5 -> throw Failure.ACTIVE.error(); // ObProj, hyperlink, query, DConBin
        default -> { }
      }
      if (cells > ExcelSheet.MAX_CELLS) throw Failure.LIMIT.error();
      records.readRemainder();
    }
  }
}
