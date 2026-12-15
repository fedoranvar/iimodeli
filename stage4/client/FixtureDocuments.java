package org.dom.iimodeli.stage4;
import android.database.*;import android.os.*;import android.provider.*;import java.io.*;
/** Isolated SAF provider exposes only generated synthetic test assets. */
public final class FixtureDocuments extends DocumentsProvider {
 static final String[] DOCS={DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_DISPLAY_NAME,DocumentsContract.Document.COLUMN_MIME_TYPE,DocumentsContract.Document.COLUMN_FLAGS,DocumentsContract.Document.COLUMN_SIZE};
 static final String[] FILES={"stage4-catalog.json","stage4-manifest.json","stage4-data.bin","stage4-data.zip"};
 public boolean onCreate(){return true;}
 public Cursor queryRoots(String[] projection){MatrixCursor c=new MatrixCursor(new String[]{DocumentsContract.Root.COLUMN_ROOT_ID,DocumentsContract.Root.COLUMN_DOCUMENT_ID,DocumentsContract.Root.COLUMN_TITLE,DocumentsContract.Root.COLUMN_FLAGS,DocumentsContract.Root.COLUMN_MIME_TYPES});c.addRow(new Object[]{"fixture","root","Stage4 fixtures",DocumentsContract.Root.FLAG_LOCAL_ONLY,"*/*"});return c;}
 void add(MatrixCursor c,String id){String mime=id.equals("root")?DocumentsContract.Document.MIME_TYPE_DIR:id.endsWith(".json")?"application/json":id.endsWith(".zip")?"application/zip":"application/octet-stream";c.addRow(new Object[]{id,id.equals("root")?"Stage4 fixtures":id,mime,0,null});}
 public Cursor queryDocument(String id,String[] projection){MatrixCursor c=new MatrixCursor(DOCS);add(c,id);return c;}
 public Cursor queryChildDocuments(String parent,String[] projection,String sort){MatrixCursor c=new MatrixCursor(DOCS);for(String id:FILES)add(c,id);return c;}
 public ParcelFileDescriptor openDocument(String id,String mode,CancellationSignal signal)throws FileNotFoundException{if(!mode.equals("r")||!java.util.Arrays.asList(FILES).contains(id))throw new FileNotFoundException();try{ParcelFileDescriptor[] pipe=ParcelFileDescriptor.createReliablePipe();new Thread(()->{try(InputStream input=getContext().getAssets().open(id);OutputStream output=new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])){byte[] buffer=new byte[65536];int n;while((n=input.read(buffer))>=0)output.write(buffer,0,n);}catch(IOException ignored){}}).start();return pipe[0];}catch(IOException e){throw new FileNotFoundException();}}
}
