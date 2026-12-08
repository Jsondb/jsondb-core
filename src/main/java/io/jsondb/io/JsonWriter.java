/*
 * Copyright (c) 2016 - 2026 Farooq Khan
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to 
 * deal in the Software without restriction, including without limitation the
 * rights to use, copy, modify, merge, publish, distribute, sublicense, and/or
 * sell copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR 
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, 
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL 
 * THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER 
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package io.jsondb.io;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.Charset;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.jsondb.CollectionMetaData;
import io.jsondb.InvalidJsonDbApiUsageException;
import io.jsondb.JsonDBConfig;
import io.jsondb.JsonDBException;
import io.jsondb.SchemaVersion;

/**
 * A special File Writer to write to the .json DB files that ensures
 * proper character encoding is used and the necessary File Locks are created.
 *
 * @author Farooq Khan
 * @version 1.0 25-Sep-2016
 */
public class JsonWriter {

  private Logger logger = LoggerFactory.getLogger(JsonWriter.class);

  private String collectionName;
  private Path collectionFile;
  private Charset charset;
  private ObjectMapper objectMapper;
  private SchemaVersion schemaVersion;
  private CollectionMetaData cmd;
  private boolean syncFolderOnWrite;

  private Path lockFilesLocation;
  private Path fileLockLocation;
  
  private FileChannel channel;

  /**
   * @deprecated use {@link #JsonWriter(JsonDBConfig, CollectionMetaData, String, Path)}
   */
  @Deprecated
  public JsonWriter(JsonDBConfig dbConfig, CollectionMetaData cmd, String collectionName, File collectionFile) throws IOException {
    this(dbConfig, cmd, collectionName, collectionFile.toPath());
  }

  public JsonWriter(JsonDBConfig dbConfig, CollectionMetaData cmd, String collectionName, Path collectionFile) throws IOException {

    this.collectionName = collectionName;
    this.collectionFile = collectionFile;
    this.charset = dbConfig.getCharset();
    this.objectMapper = dbConfig.getObjectMapper();
    this.schemaVersion = new SchemaVersion(cmd.getSchemaVersion());
    this.cmd = cmd;
    this.syncFolderOnWrite = dbConfig.isSyncFolderOnWrite();
    
    this.lockFilesLocation = collectionFile.resolveSibling("lock");
    this.fileLockLocation = lockFilesLocation.resolve(collectionFile.getFileName() + ".lock");
    
    Files.createDirectories(lockFilesLocation);
    channel = FileChannel.open(fileLockLocation, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
  }
  
  private FileLock acquireLock() throws IOException {
    try {
      FileLock fileLock= channel.lock();
      return fileLock;
    } catch (IOException e) {
      try {
        channel.close();
      } catch (IOException e1) {
        logger.error("Failed while closing lock file channel for collection file {}", collectionFile.getFileName());
      }
      throw e;
    }
  }
  
  private void releaseLock(FileLock lock) {
    try {
      if(lock != null && lock.isValid()) {
        lock.release();
      }
    } catch (IOException e) {
      logger.error("Failed to release lock for collection file {}", collectionFile.getFileName(), e);
    }
    try {
      channel.close();
    } catch (IOException e) {
      logger.error("Failed to close FileChannel for collection file {}", collectionFile.getFileName(), e);
    }
  }

  /**
   * Atomically replaces the collection file with the fully written temporary file.
   *
   * If the move fails the collection file is left as it was, so the caller must not apply the
   * change in memory either. The temporary file is deleted and a JsonDBException is thrown
   * rather than reporting success (issue #15).
   */
  private void moveIntoPlace(Path tFile) {
    try {
      // Whether an atomic move replaces the target is up to the file system: the disk does, Jimfs only
      // with REPLACE_EXISTING, which the disk ignores for an atomic move
      Files.move(tFile, collectionFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      if (syncFolderOnWrite) {
        syncDirectory(collectionFile.toAbsolutePath().getParent());
      }
    } catch (IOException e) {
      deleteQuietly(tFile);
      throw failedToSave("could not replace collection file " + collectionFile.toAbsolutePath(), e);
    }
  }

  private JsonDBException failedToSave(String reason, IOException cause) {
    return new JsonDBException("Failed to save collection " + collectionName + ", " + reason
        + "; nothing was changed", cause);
  }

  /**
   * The one write path behind every public method: writes the schema version line and then the
   * documents, one per line, to a temporary file in the database folder, and atomically moves it over
   * the collection file, all while holding the collection's file lock.
   *
   * @param documents the documents the collection file must contain, in order
   * @param ignoreReadonly write even if the collection is loaded readonly; schema updates need this
   * @param lineTransform applied to each serialized document before it is written, or null
   * @return true; a write that does not replace the collection file throws instead
   * @throws JsonDBException if the lock or the temporary file could not be had, or the temporary file
   *         could not be written or moved into place, with the IOException as its cause; the collection
   *         file is unchanged then. It is not logged, the caller gets it (issue #120).
   */
  private boolean writeCollectionFile(Collection<?> documents, boolean ignoreReadonly, UnaryOperator<String> lineTransform) {
    if (!ignoreReadonly && cmd.isReadOnly()) {
      releaseLock(null);
      throw new InvalidJsonDbApiUsageException("Failed to modify collection, Collection is loaded as readonly");
    }
    FileLock lock = null;
    try {
      try {
        lock = acquireLock();
      } catch (IOException e) {
        throw failedToSave("could not lock the collection file", e);
      }

      Path tFile;
      try {
        tFile = createTempFile();
      } catch (IOException e) {
        throw failedToSave("could not create a temporary file in " + collectionFile.toAbsolutePath().getParent(), e);
      }
      // On the disk a FileOutputStream, whose sync() is a plain fsync. FileChannel.force() is F_FULLFSYNC
      // on macOS with Java 9 and later, which makes every write several times slower. Other file systems
      // such as Jimfs only offer the channel.
      FileOutputStream tFos = null;
      FileChannel tChannel = null;
      try {
        if (tFile.getFileSystem() == FileSystems.getDefault()) {
          tFos = new FileOutputStream(tFile.toFile());
        } else {
          tChannel = FileChannel.open(tFile, StandardOpenOption.WRITE);
        }
      } catch (IOException e) {
        deleteQuietly(tFile);
        throw failedToSave("could not open temporary file " + tFile.toAbsolutePath(), e);
      }

      try (OutputStream out = null != tFos ? tFos : Channels.newOutputStream(tChannel);
           BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, charset))) {
        writer.write(objectMapper.writeValueAsString(schemaVersion));
        writer.newLine();
        for (Object document : documents) {
          String documentData = objectMapper.writeValueAsString(document);
          writer.write(null == lineTransform ? documentData : lineTransform.apply(documentData));
          writer.newLine();
        }
        writer.flush();
        // Force the data to disk before the rename makes it the collection file, so that a crash or
        // power loss cannot leave an empty or partly written collection file behind
        if (null != tFos) {
          tFos.getFD().sync();
        } else {
          tChannel.force(true);
        }
      } catch (JsonProcessingException e) {
        deleteQuietly(tFile);
        throw new InvalidJsonDbApiUsageException("Failed Json Processing for collection " + collectionName, e);
      } catch (IOException e) {
        deleteQuietly(tFile);
        throw failedToSave("could not write temporary file " + tFile.toAbsolutePath(), e);
      }

      moveIntoPlace(tFile);
      return true;
    } finally {
      releaseLock(lock);
    }
  }

  /**
   * Creates an empty temporary file next to the collection file, on the same file system so that it can
   * be moved over it, and named like File.createTempFile names it.
   * Files.createTempFile is not used because it makes the file readable by its owner only, and the
   * temporary file becomes the collection file.
   */
  private Path createTempFile() throws IOException {
    while (true) {
      long n = ThreadLocalRandom.current().nextLong();
      Path tFile = collectionFile.resolveSibling(collectionName + Long.toUnsignedString(n) + ".tmp");
      try {
        return Files.createFile(tFile);
      } catch (FileAlreadyExistsException e) {
        // Taken by another temporary file, try another name
      }
    }
  }

  /**
   * Forces the folder's entries, and so the rename that replaced the collection file, to disk; see
   * JsonDBConfig#setSyncFolderOnWrite. Opening a folder this way is not supported everywhere (e.g.
   * Windows); the rename is still atomic there, just not yet forced to disk.
   */
  private void syncDirectory(Path directory) {
    try (FileChannel folder = FileChannel.open(directory, StandardOpenOption.READ)) {
      folder.force(true);
    } catch (IOException | UnsupportedOperationException e) {
      logger.debug("Could not force folder {} to disk after replacing collection file {}", directory, collectionFile.getFileName(), e);
    }
  }

  private void deleteQuietly(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      logger.error("Failed to delete temporary collection file {}", file.getFileName(), e);
    }
  }

  /**
   * A utility method that appends the provided object to the end of collection
   * file in a atomic way
   *
   * @param collection existing collection
   * @param objectToSave new Object that is being inserted or updated.
   * @param <T> Type annotated with {@link io.jsondb.annotation.Document} annotation
   *            and member of the baseScanPackage
   * @return true; a write that fails throws instead of returning false
   * @throws JsonDBException if the collection file could not be replaced, with the IOException as its
   *         cause; the file is unchanged then
   */
  public <T> boolean appendToJsonFile(Collection<T> collection, Object objectToSave) {
    List<Object> documents = new ArrayList<Object>(collection);
    documents.add(objectToSave);
    return writeCollectionFile(documents, false, null);
  }

  /**
   * A utility method that appends the provided collection of objects to the end of collection
   * file in a atomic way
   *
   * @param collection existing collection
   * @param batchToSave collection of objects to append.
   * @param <T> Type annotated with {@link io.jsondb.annotation.Document} annotation
   *            and member of the baseScanPackage
   * @return true; a write that fails throws instead of returning false
   * @throws JsonDBException if the collection file could not be replaced, with the IOException as its
   *         cause; the file is unchanged then
   */
  public <T> boolean appendToJsonFile(Collection<T> collection, Collection<? extends T> batchToSave) {
    List<Object> documents = new ArrayList<Object>(collection);
    documents.addAll(batchToSave);
    return writeCollectionFile(documents, false, null);
  }

  /**
   * A utility method that substracts the provided Ids and writes rest of the collection to
   * file in a atomic way
   *
   * @param collection existing collection
   * @param id id of objects to be removed.
   * @param <T> Type annotated with {@link io.jsondb.annotation.Document} annotation
   *            and member of the baseScanPackage
   * @return true; a write that fails throws instead of returning false
   * @throws JsonDBException if the collection file could not be replaced, with the IOException as its
   *         cause; the file is unchanged then
   */
  public <T> boolean removeFromJsonFile(Map<Object, T> collection, Object id) {
    List<Object> documents = new ArrayList<Object>(collection.size());
    for (Entry<Object, T> entry : collection.entrySet()) {
      if (!entry.getKey().equals(id)) {
        documents.add(entry.getValue());
      }
    }
    return writeCollectionFile(documents, false, null);
  }

  /**
   * A utility method that subtracts the provided Ids and writes rest of the collection to
   * file in a atomic way
   *
   * @param collection existing collection
   * @param removeIds ids of objects to be removed.
   * @param <T> Type annotated with {@link io.jsondb.annotation.Document} annotation
   *            and member of the baseScanPackage
   * @return true; a write that fails throws instead of returning false
   * @throws JsonDBException if the collection file could not be replaced, with the IOException as its
   *         cause; the file is unchanged then
   */
  public <T> boolean removeFromJsonFile(Map<Object, T> collection, Set<Object> removeIds) {
    List<Object> documents = new ArrayList<Object>(collection.size());
    for (Entry<Object, T> entry : collection.entrySet()) {
      if (!removeIds.contains(entry.getKey())) {
        documents.add(entry.getValue());
      }
    }
    return writeCollectionFile(documents, false, null);
  }

  /**
   * A utility method that updates the provided collection of objects into the existing collection
   * file in a atomic way
   *
   * @param collection existing collection
   * @param id the id of object to save
   * @param objectToSave the actual object to save.
   * @param <T> Type annotated with {@link io.jsondb.annotation.Document} annotation
   *            and member of the baseScanPackage
   * @return true; a write that fails throws instead of returning false
   * @throws JsonDBException if the collection file could not be replaced, with the IOException as its
   *         cause; the file is unchanged then
   */
  public <T> boolean updateInJsonFile(Map<Object, T> collection, Object id, T objectToSave) {
    List<Object> documents = new ArrayList<Object>(collection.size());
    for (Entry<Object, T> entry : collection.entrySet()) {
      documents.add(entry.getKey().equals(id) ? objectToSave : entry.getValue());
    }
    return writeCollectionFile(documents, false, null);
  }

  /**
   * A utility method that updates the provided collection of objects into the existing collection
   * file in a atomic way
   *
   * @param collection existing collection
   * @param modifiedObjects objects to update.
   * @param <T> Type annotated with {@link io.jsondb.annotation.Document} annotation
   *            and member of the baseScanPackage
   * @return true; a write that fails throws instead of returning false
   * @throws JsonDBException if the collection file could not be replaced, with the IOException as its
   *         cause; the file is unchanged then
   */
  public <T> boolean updateInJsonFile(Map<Object, T> collection, Map<Object, T> modifiedObjects) {
    List<Object> documents = new ArrayList<Object>(collection.size());
    for (Entry<Object, T> entry : collection.entrySet()) {
      documents.add(modifiedObjects.containsKey(entry.getKey()) ? modifiedObjects.get(entry.getKey()) : entry.getValue());
    }
    return writeCollectionFile(documents, false, null);
  }

  /**
   * A utility method that completely replaces the contents of .json with the provided collection
   * in a atomic way
   *
   * @param collection existing collection
   * @param ignoreReadonly force rewrite even if the collection is marked readonly this is necessary for schemaupdate.
   * @param <T> Type annotated with {@link io.jsondb.annotation.Document} annotation
   *            and member of the baseScanPackage
   * @return true; a write that fails throws instead of returning false
   * @throws JsonDBException if the collection file could not be replaced, with the IOException as its
   *         cause; the file is unchanged then
   */
  public <T> boolean reWriteJsonFile(Collection<T> collection, boolean ignoreReadonly) {
    return writeCollectionFile(collection, ignoreReadonly, null);
  }

  /**
   * A utility method renames a particular key for the entire contents of .json in a atomic way
   *
   * @param collection existing collection
   * @param ignoreReadonly force rewrite even if the collection is marked readonly this is necessary for schemaupdate.
   * @param oldKey String representing the old key/field
   * @param newKey String representing the new key/field
   * @param <T> Type annotated with {@link io.jsondb.annotation.Document} annotation
   *            and member of the baseScanPackage
   * @return true; a write that fails throws instead of returning false
   * @throws JsonDBException if the collection file could not be replaced, with the IOException as its
   *         cause; the file is unchanged then
   * @deprecated JsonDB no longer uses this: updateCollectionSchema renames properties in the parsed
   *             documents instead (issue #57), because a text replacement can also change a matching
   *             key inside a nested object or a string value. It will be removed in a future release.
   */
  @Deprecated
  public <T> boolean renameKeyInJsonFile(Collection<T> collection, boolean ignoreReadonly, String oldKey, String newKey) {
    // Matching the quotes and colon keeps a value that happens to contain the key name intact. It does
    // break if single quotes (invalid JSON) are used together with JsonParser.Feature.ALLOW_SINGLE_QUOTES
    final String oldKeyWithQuotes = "\"" + oldKey + "\":";
    final String newKeyWithQuotes = "\"" + newKey + "\":";
    return writeCollectionFile(collection, ignoreReadonly, line -> line.replace(oldKeyWithQuotes, newKeyWithQuotes));
  }
}
