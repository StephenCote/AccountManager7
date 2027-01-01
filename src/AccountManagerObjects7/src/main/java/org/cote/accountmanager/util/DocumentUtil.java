package org.cote.accountmanager.util;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

import javax.swing.text.BadLocationException;

import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.parser.wordperfect.WordPerfectParser;
import org.apache.tika.sax.BodyContentHandler;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.provider.IProvider;
import org.cote.accountmanager.provider.ProviderUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.ModelSchema;
import org.cote.accountmanager.schema.type.GroupEnumType;

public class DocumentUtil {
	public static final Logger logger = LogManager.getLogger(DocumentUtil.class);

	/** MIME types that require binary extraction (Tika or POI) rather than raw UTF-8 read. */
	public static final Set<String> OFFICE_CONTENT_TYPES = Set.of(
		"application/msword",                                                         // .doc  (POI HWPF)
		"application/vnd.openxmlformats-officedocument.wordprocessingml.document",    // .docx (Tika OOXML)
		"application/rtf",                                                            // .rtf  (Tika)
		"text/rtf",                                                                   // .rtf  (alt MIME)
		"application/wordperfect",                                                    // .wpd  WP6+ (Tika WPDParser)
		"application/x-wordperfect",                                                  // .wpd  WP5 and earlier
		"application/vnd.wordperfect"                                                 // .wpd  IANA-registered
	);

	/**
	 * Rich Text Format signature ("{\rtf"). RTF is text, but it is markup, not prose: read raw it fills the vector store
	 * and summaries with control words (UAT 8, 2027-01-01 — an uploaded .rtf is typed text/richtext by ContentTypeUtil,
	 * and every text/* type used to be read as plain UTF-8 before the office check ran). Any text/* content that starts
	 * with this signature, whatever its declared type, is extracted through Tika as application/rtf.
	 */
	private static final byte[] RTF_MAGIC = { '{', '\\', 'r', 't', 'f' };

	/** True when the bytes are an RTF document (start with "{\rtf", optionally after a UTF-8 BOM). */
	public static boolean isRtf(byte[] data) {
		if (data == null) return false;
		if (startsWith(data, RTF_MAGIC)) return true;
		return data.length > 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF
			&& java.util.Arrays.equals(java.util.Arrays.copyOfRange(data, 3, Math.min(data.length, 3 + RTF_MAGIC.length)), RTF_MAGIC);
	}

	/** OLE2 Compound File Binary Format header (legacy .doc/.xls/.ppt). */
	private static final byte[] OLE2_MAGIC = { (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1 };
	/** ZIP local-file-header magic ("PK\003\004"), the container for OOXML .docx. */
	private static final byte[] ZIP_MAGIC = { 0x50, 0x4B, 0x03, 0x04 };
	/**
	 * WordPerfect document prefix (0xFF "WPC"). Byte 8 is the product type (0x01 = WordPerfect),
	 * byte 9 the file type (0x0A = document), byte 10 the major version (0x02 = WP6.x, 0x00 = WP5.x;
	 * Tika's WordPerfectParser reads both), byte 11 the minor version.
	 */
	private static final byte[] WPC_MAGIC = { (byte) 0xFF, 0x57, 0x50, 0x43 };
	/** Offset of the major-version byte in a WordPerfect header. */
	private static final int WPC_MAJOR_VERSION_OFFSET = 10;

	/**
	 * Recover a document's true office content type from its container magic bytes.
	 * <p>
	 * A legacy {@code .doc} uploaded through a generic data/note path frequently arrives with no
	 * content type (or {@code text/plain}); trusting that label reads the OLE2 binary container as
	 * raw UTF-8 and produces garbage. Sniffing the first bytes lets extraction route the record to
	 * the correct parser regardless of the (wrong) declared type.
	 * <p>
	 * WordPerfect is included because a declared type derived from the file EXTENSION is actively
	 * wrong for a large share of real-world WordPerfect files: they are routinely named {@code .DOC}.
	 * {@link ContentTypeUtil#getTypeFromExtension(String)} then reports {@code application/msword},
	 * {@link #readDocument(byte[], int, String)} routes that to POI HWPF, and HWPF cannot read a
	 * non-OLE2 container, so extraction returns null. Measured 2026-09-13 over a 196-file corpus:
	 * 113 WordPerfect files, of which **81 were named {@code .DOC}**; {@code 5NIGHTS.DOC} extracted
	 * as {@code null} under the declared {@code application/msword} and **10,861 characters** once
	 * the type was corrected to {@code application/wordperfect}.
	 * <p>
	 * WP5.x (major version {@code 0x00}) is reported as {@code application/x-wordperfect}. Both
	 * WordPerfect types are extracted by {@link #readDocument(byte[], int, String)} through Tika's
	 * {@code WordPerfectParser} directly (see the note there on why not {@code AutoDetectParser}).
	 *
	 * @param data raw document bytes
	 * @return {@code application/msword} for an OLE2 compound file, the OOXML wordprocessing type
	 *         for a ZIP container, {@code application/wordperfect} (WP6+) or
	 *         {@code application/x-wordperfect} (WP5.x) for a WordPerfect document, or {@code null}
	 *         when the bytes are not a recognised office container (caller should treat as plain text)
	 */
	public static String sniffOfficeContentType(byte[] data) {
		if (startsWith(data, OLE2_MAGIC)) {
			return "application/msword";
		}
		if (startsWith(data, ZIP_MAGIC)) {
			return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
		}
		if (startsWith(data, WPC_MAGIC)) {
			/// Guard the length: a truncated WordPerfect header still matches the 4-byte prefix.
			if (data.length > WPC_MAJOR_VERSION_OFFSET && data[WPC_MAJOR_VERSION_OFFSET] == 0x00) {
				return "application/x-wordperfect";
			}
			return "application/wordperfect";
		}
		return null;
	}

	private static boolean startsWith(byte[] data, byte[] prefix) {
		if (data == null || data.length < prefix.length) {
			return false;
		}
		for (int i = 0; i < prefix.length; i++) {
			if (data[i] != prefix[i]) {
				return false;
			}
		}
		return true;
	}

	public static BaseRecord getRecord(BaseRecord owner, String modelName, String name, String path) {
		return getRecord(owner, modelName, name, path, true);
	}
	public static BaseRecord getRecord(BaseRecord owner, String modelName, String name, String path, boolean full) {
		return getRecord(owner, modelName, name, path, full, true);
	}

	public static BaseRecord getRecord(BaseRecord owner, String modelName, String name, String path, boolean full, boolean useCache) {
		BaseRecord dat = null;
		BaseRecord group = IOSystem.getActiveContext().getPathUtil().makePath(owner, ModelNames.MODEL_GROUP, path,
				GroupEnumType.DATA.toString(), owner.get(FieldNames.FIELD_ORGANIZATION_ID)
		);
		if (group != null) {
			Query q = QueryUtil.createQuery(modelName, FieldNames.FIELD_GROUP_ID, group.get(FieldNames.FIELD_ID));
			q.field(FieldNames.FIELD_NAME, name);
			if(full) {
				q.planMost(true);
			}
			if(!useCache) {
				q.setCache(false);
			}

			dat = IOSystem.getActiveContext().getAccessPoint().find(owner, q);
		} else {
			logger.warn("Group is null: " + path);
		}
		return dat;
	}
	
	public static BaseRecord getData(BaseRecord owner, String name, String path) {
		return getRecord(owner, ModelNames.MODEL_DATA, name, path);
	}
	
	public static BaseRecord getNote(BaseRecord owner, String name, String path) {
		return getRecord(owner, ModelNames.MODEL_NOTE, name, path);
	}

	public static BaseRecord getNote(BaseRecord owner, String name, String path, boolean useCache) {
		return getRecord(owner, ModelNames.MODEL_NOTE, name, path, true, useCache);
	}
	
	public static BaseRecord getCreateNote(BaseRecord owner, String name, String path, String textContents) {
		BaseRecord dat = getRecord(owner, ModelNames.MODEL_NOTE, name, path);
		BaseRecord datT = null;

		if (dat == null) {
			if(textContents == null || textContents.length() == 0) {
				logger.error("Invalid text contents");
				return null;
			}
			try {
				datT = RecordFactory.newInstance(ModelNames.MODEL_NOTE);
				datT.set(FieldNames.FIELD_NAME, name);
				datT.set(FieldNames.FIELD_GROUP_PATH, path);
				datT.set(FieldNames.FIELD_TEXT, textContents);
				dat = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_NOTE, owner, datT, null);
				dat = IOSystem.getActiveContext().getAccessPoint().create(owner, dat);

			} catch (FieldException | ModelNotFoundException | ValueException | FactoryException e) {
				logger.error(e);
			}
		}
		return dat;
	}
	
	public static BaseRecord getCreateData(BaseRecord owner, String name, String path, String textContents) {
		BaseRecord dat = getData(owner, name, path);
		BaseRecord datT = null;

		if (dat == null) {
			if(textContents == null || textContents.length() == 0) {
				logger.error("Invalid text contents");
				return null;
			}
			try {
				datT = RecordFactory.newInstance(ModelNames.MODEL_DATA);
				datT.set(FieldNames.FIELD_NAME, name);
				datT.set(FieldNames.FIELD_GROUP_PATH, path);
				datT.set(FieldNames.FIELD_BYTE_STORE, textContents.getBytes());
				datT.set(FieldNames.FIELD_CONTENT_TYPE, "text/plain");
				dat = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_DATA, owner, datT, null);
				dat = IOSystem.getActiveContext().getAccessPoint().create(owner, dat);

			} catch (FieldException | ModelNotFoundException | ValueException | FactoryException e) {
				logger.error(e);
			}
		}
		return dat;
	}
	
	/**
	 * Apply a named tag to {@code targetObj}. The tag is created in (or found in) the Tags group of the
	 * world the target lives in — see {@link #getCreateContextTag} — and only falls back to the
	 * caller's {@code ~/Tags} when the target is not inside a world, or the caller may not create there.
	 * <p>
	 * Until 2026-12-02 this always used {@code ~/Tags}, so tagging a PictureBook character's portrait
	 * (stored under {@code .../Worlds/<book>/Gallery/Characters/<name>}) scattered the book's tags into
	 * whichever user's home happened to run the tagger, instead of the book world's {@code tagsGroup}.
	 */
	public static boolean applyTag(BaseRecord user, String tagName, String tagType, BaseRecord targetObj, boolean enable) {
		BaseRecord tag = getCreateContextTag(user, tagName, tagType, targetObj);
		boolean outBool = false;
		if(tag != null) {
			outBool = IOSystem.getActiveContext().getMemberUtil().member(user, tag, targetObj, null, true);
		}
		return outBool;
	}
	
	public static BaseRecord getCreateTag(BaseRecord user, String name, String type) {
		BaseRecord group = IOSystem.getActiveContext().getAccessPoint().make(user, ModelNames.MODEL_GROUP, "~/Tags", GroupEnumType.DATA.toString());
		if(group != null) {
			return getCreateTag(user, name, type, group);
		}
		return null;
	}
	
	/** Path segment that introduces a world directory: {@code WorldFactory} roots every world at {@code <worldsPath>/<worldName>}. */
	private static final String WORLDS_SEGMENT = "/Worlds/";

	/**
	 * The {@code Tags} group path of the world containing {@code groupPath}, or null when the path is not
	 * inside a world. {@code WorldFactory.implement} creates the world's {@code tagsGroup} at
	 * {@code <worldsPath>/<worldName>/Tags}, and every world subgroup (Gallery, Population, ...) sits under
	 * {@code <worldsPath>/<worldName>}, so the world root is everything through the segment after
	 * {@code /Worlds/}. Covers book worlds, series worlds and grid worlds alike. Pure string logic.
	 */
	public static String worldTagsPath(String groupPath) {
		if(groupPath == null) {
			return null;
		}
		int i = groupPath.indexOf(WORLDS_SEGMENT);
		if(i < 0) {
			return null;
		}
		String rest = groupPath.substring(i + WORLDS_SEGMENT.length());
		int slash = rest.indexOf('/');
		String worldName = (slash >= 0) ? rest.substring(0, slash) : rest;
		if(worldName.isEmpty()) {
			return null;
		}
		return groupPath.substring(0, i + WORLDS_SEGMENT.length()) + worldName + "/Tags";
	}

	/**
	 * Find (never create) the Tags group of the world {@code target} belongs to, or null.
	 * Uses the target's groupPath, reading its group by groupId when the path was not projected.
	 * Find-only on purpose: tagging is a side effect of reading/generating an image, and a missing world
	 * Tags group is a world-initialization problem, not something a tag write should repair.
	 */
	public static BaseRecord findWorldTagsGroup(BaseRecord user, BaseRecord target) {
		if(user == null || target == null || !target.hasField(FieldNames.FIELD_GROUP_ID)) {
			return null;
		}
		String groupPath = target.hasField(FieldNames.FIELD_GROUP_PATH) ? target.get(FieldNames.FIELD_GROUP_PATH) : null;
		if(groupPath == null) {
			Long groupId = target.get(FieldNames.FIELD_GROUP_ID);
			if(groupId != null && groupId > 0L) {
				try {
					BaseRecord grp = IOSystem.getActiveContext().getReader().read(ModelNames.MODEL_GROUP, groupId);
					if(grp != null) {
						groupPath = grp.get(FieldNames.FIELD_PATH);
					}
				}
				catch(Exception e) {
					logger.warn("findWorldTagsGroup: could not read group " + groupId + ": " + e.getMessage());
				}
			}
		}
		String tagsPath = worldTagsPath(groupPath);
		if(tagsPath == null) {
			return null;
		}
		long orgId = user.get(FieldNames.FIELD_ORGANIZATION_ID);
		return IOSystem.getActiveContext().getPathUtil().findPath(user, ModelNames.MODEL_GROUP, tagsPath, GroupEnumType.DATA.toString(), orgId);
	}

	/**
	 * Get or create a tag where it belongs relative to {@code target}: the containing world's Tags group
	 * when there is one, otherwise {@code ~/Tags} (unchanged legacy behavior, via {@link #getCreateTag(BaseRecord, String, String)}).
	 * <p>
	 * A tag created in a world group is created through {@code AccessPoint.create} as {@code user}, so
	 * PBAC decides whether this caller may add to the shared group (the {@code ~/Tags} branch is the
	 * caller's own home and keeps its existing write path). If the create is denied, it logs and falls back to
	 * {@code ~/Tags}, so a reader who may tag an image but not write the world still gets a tag.
	 */
	public static BaseRecord getCreateContextTag(BaseRecord user, String name, String type, BaseRecord target) {
		BaseRecord worldTags = findWorldTagsGroup(user, target);
		if(worldTags != null) {
			Query q = QueryUtil.createQuery(ModelNames.MODEL_TAG, FieldNames.FIELD_GROUP_ID, worldTags.get(FieldNames.FIELD_ID));
			q.field(FieldNames.FIELD_NAME, name);
			q.field(FieldNames.FIELD_TYPE, type);
			BaseRecord rec = IOSystem.getActiveContext().getSearch().findRecord(q);
			if(rec != null) {
				return rec;
			}
			try {
				ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, worldTags.get(FieldNames.FIELD_PATH));
				plist.parameter(FieldNames.FIELD_NAME, name);
				BaseRecord ntag = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_TAG, user, null, plist);
				ntag.set(FieldNames.FIELD_TYPE, type);
				BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, ntag);
				if(created != null) {
					return created;
				}
				logger.warn("getCreateContextTag: not permitted to create tag '" + name + "' in " + worldTags.get(FieldNames.FIELD_PATH) + "; using ~/Tags");
			}
			catch(FactoryException | FieldException | ValueException | ModelNotFoundException e) {
				logger.error(e);
			}
		}
		return getCreateTag(user, name, type);
	}

	/**
	 * Delete a tag AND its membership rows. A plain {@code AccessPoint.delete} of a {@code data.tag} removes
	 * the tag row only: {@code DBWriter.delete} does not clear the tag's own participations
	 * ({@code participationId = tag.id}), so they are left orphaned. The authorized delete runs first and
	 * decides everything; the participation cleanup (which is not PBAC-gated) runs only after it succeeded.
	 * @return the number of membership rows removed, or -1 when the tag was not deleted (not a tag, or denied).
	 */
	public static int deleteTag(BaseRecord user, BaseRecord tag) {
		if(user == null || tag == null || !ModelNames.MODEL_TAG.equals(tag.getSchema())) {
			return -1;
		}
		if(!IOSystem.getActiveContext().getAccessPoint().delete(user, tag)) {
			return -1;
		}
		return IOSystem.getActiveContext().getMemberUtil().deleteMembers(tag, null);
	}

	public static BaseRecord getCreateTag(BaseRecord user, String name, String type, BaseRecord group) {
		Query q = QueryUtil.createQuery(ModelNames.MODEL_TAG, FieldNames.FIELD_GROUP_ID, group.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_TYPE, type);
		BaseRecord rec = IOSystem.getActiveContext().getSearch().findRecord(q);
		if(rec == null) {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, group.get(FieldNames.FIELD_PATH));
			plist.parameter(FieldNames.FIELD_NAME, name);
			try {
				rec = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_TAG, user, null, plist);
				rec.set(FieldNames.FIELD_TYPE, type);
				IOSystem.getActiveContext().getRecordUtil().createRecord(rec);
			}
			catch(FactoryException | FieldException | ValueException | ModelNotFoundException e) {
				logger.error(e);
			}
		}
		return rec;
	}
	
	
	public static String getStringContent(BaseRecord model) {
		String content = null;
		ModelSchema ms = RecordFactory.getSchema(model.getSchema());
		if(ms.getVector() != null) {
			IProvider prov = ProviderUtil.getProviderInstance(ms.getVector());
			logger.info("Vector provider " + ms.getVector());
			if(prov != null) {
				content = prov.describe(ms, model);
			}
			else {
				logger.error("Vector provider could not be instantiated: " + ms.getVector());
			}
		}
		else if(model.inherits(ModelNames.MODEL_CRYPTOBYTESTORE)) {
			if(!model.hasField(FieldNames.FIELD_BYTE_STORE)) {
				IOSystem.getActiveContext().getReader().populate(model, new String[] { FieldNames.FIELD_CONTENT_TYPE, FieldNames.FIELD_BYTE_STORE });
			}
			String contentType = model.get(FieldNames.FIELD_CONTENT_TYPE);
			if(contentType != null) {
				 try {

					boolean textual = contentType.startsWith("text/") || contentType.equals("application/x-javascript") || contentType.equals("application/json");
					byte[] raw = (textual && !OFFICE_CONTENT_TYPES.contains(contentType)) ? ByteModelUtil.getValue(model) : null;
					if(raw != null && isRtf(raw)) {
						/// text/richtext (ContentTypeUtil's type for .rtf) or any text/* that is really RTF: extract, don't read raw.
						content = readDocument(raw, Integer.MAX_VALUE, "application/rtf");
					}
					else if(textual && !OFFICE_CONTENT_TYPES.contains(contentType)) {
						content = ByteModelUtil.getValueString(model);
					}
					else if(contentType.equals("application/pdf")) {
						content = readPDF(ByteModelUtil.getValue(model));
					}
					else if(OFFICE_CONTENT_TYPES.contains(contentType)) {
						content = readDocument(ByteModelUtil.getValue(model), Integer.MAX_VALUE, contentType);
					}
					else {
						logger.warn("Unhandled content type: " + contentType);
					}
				} catch (ValueException | FieldException e) {
					logger.error(e);
				}

			}
		}
		else if(model.hasField(FieldNames.FIELD_TEXT)) {
			content = model.get(FieldNames.FIELD_TEXT);
		}
		else {
			logger.warn("Unhandled model: " + model.getSchema());
		}
		return content;
	}
	
	public static String readRtf(String file) {
	   var rtfEK = new javax.swing.text.rtf.RTFEditorKit();
	   var rtf = rtfEK.createDefaultDocument();
	   String outStr = null;
	   try {
		   rtfEK.read(new java.io.ByteArrayInputStream(FileUtil.getFile(file)), rtf, 0);
		   outStr = rtf.getText(0, rtf.getLength());
		} catch (IOException | BadLocationException e) {
			logger.error(e);
			e.printStackTrace();
		}
	   return outStr;
	}
	
    public static String readDocument(String file) {
    	String out = null;
    	try {
	    	InputStream fileStream = new FileInputStream(file);
	    	AutoDetectParser parser = new AutoDetectParser();
	    	Metadata metadata = new Metadata();
	    	BodyContentHandler handler = new BodyContentHandler(Integer.MAX_VALUE);
	    	//XXX PDFParserConfig pdfConfig = new PDFParserConfig();
	    	//XXX pdfConfig.setExtractInlineImages(true);
	    	//XXX parseContext.set(PDFParserConfig.class, pdfConfig);
	    	//ParseContext parseContext = new ParseContext();
	    	//parseContext.set(Parser.class, parser);
	    	// , parseContext
	    	parser.parse(fileStream, handler, metadata);
			out = replaceSmartQuotes(handler.toString());

    	}
    	catch(Exception e) {
    		logger.error(e);
    		e.printStackTrace();
    	}
    	return out;
    }

    /**
     * Extract text from a legacy Word 97-2003 .doc binary using Apache POI HWPF.
     * <p>
     * Tika's {@link AutoDetectParser} without a content-type hint may fall back to
     * a generic OLE2 stream dump for these files, producing upper-ASCII binary garbage
     * instead of readable prose. Direct POI extraction is unambiguous.
     *
     * @param data raw bytes of the .doc (OLE2/HWPF) file
     * @return extracted plain text, or {@code null} on failure
     */
    static String readDocFile(byte[] data) {
    	try (HWPFDocument doc = new HWPFDocument(new ByteArrayInputStream(data));
    	     WordExtractor extractor = new WordExtractor(doc)) {
    		return replaceSmartQuotes(extractor.getText());
    	} catch (Exception e) {
    		logger.error("POI HWPF .doc extraction failed: {}", e.getMessage(), e);
    		return null;
    	}
    }
    
    public static String readDocument(byte[] data) {
    	String out = null;
    	try {
	    	ByteArrayInputStream bais = new ByteArrayInputStream(data);
	    	AutoDetectParser parser = new AutoDetectParser();
	    	Metadata metadata = new Metadata();
	    	BodyContentHandler handler = new BodyContentHandler(Integer.MAX_VALUE);
	    	parser.parse(bais, handler, metadata);
			out = replaceSmartQuotes(handler.toString());

    	}
    	catch(Exception e) {
    		logger.error(e);
    		e.printStackTrace();
    	}
    	return out;
    }

    /**
     * Bounded byte[] document extraction. {@code maxChars} caps the number of characters Tika will
     * accumulate, bounding heap against a crafted/oversized upload — the unbounded
     * {@link #readDocument(byte[])} uses {@code BodyContentHandler(Integer.MAX_VALUE)}, which is
     * effectively unbounded. Returns null if extraction fails or the content exceeds {@code maxChars}.
     */
    public static String readDocument(byte[] data, int maxChars) {
    	String out = null;
    	try {
	    	ByteArrayInputStream bais = new ByteArrayInputStream(data);
	    	AutoDetectParser parser = new AutoDetectParser();
	    	Metadata metadata = new Metadata();
	    	BodyContentHandler handler = new BodyContentHandler(maxChars);
	    	parser.parse(bais, handler, metadata);
			out = replaceSmartQuotes(handler.toString());

    	}
    	catch(Exception e) {
    		logger.error(e);
    		e.printStackTrace();
    	}
    	return out;
    }

    /**
     * Bounded extraction with an explicit content-type hint.
     * <p>
     * Routes {@code application/msword} (.doc) to {@link #readDocFile(byte[])} (Apache POI
     * HWPF) to avoid the OLE2-stream-dump fallback that Tika's {@code AutoDetectParser}
     * may produce when the HWPF-specific parser is not preferred by detection alone.
     * WordPerfect bytes (0xFF "WPC" magic, whatever the declared type) go to Tika's
     * {@code WordPerfectParser} directly. All other
     * content types go through {@code AutoDetectParser} with the hint set in
     * {@link Metadata} so Tika can select the correct parser without relying solely on
     * magic-byte detection.
     *
     * @param data        raw bytes of the document
     * @param maxChars    maximum characters to extract; bounds heap against oversized uploads
     * @param contentType MIME type of the document, or {@code null} for pure auto-detection
     * @return extracted plain text, or {@code null} on failure
     */
    public static String readDocument(byte[] data, int maxChars, String contentType) {
    	if ("application/msword".equalsIgnoreCase(contentType)) {
    		String text = readDocFile(data);
    		if (text != null && maxChars > 0 && text.length() > maxChars) {
    			text = text.substring(0, maxChars);
    		}
    		return text;
    	}
    	String out = null;
    	try {
	    	ByteArrayInputStream bais = new ByteArrayInputStream(data);
	    	/// WordPerfect goes straight to WordPerfectParser, never AutoDetectParser. Tika's mime magic
	    	/// (tika-mimetypes.xml, 3.1.0) only resolves "version=6.x" for header bytes 0x0201 at offset
	    	/// 10 — WP 6.1. A WP 6.0 file (0x0200) detects as bare application/vnd.wordperfect, which no
	    	/// parser claims, so AutoDetectParser falls to EmptyParser and returns "" with no error.
	    	/// WordPerfectParser itself dispatches on the major version (WP5 or WP6) from the prefix
	    	/// area and reads 6.0 fine. Measured 2026-11-04: NAKEDANG.DOC (6.0) extracted 0 characters
	    	/// via AutoDetectParser, 5NIGHTS.DOC (6.1) 10,861.
	    	Parser parser = startsWith(data, WPC_MAGIC) ? new WordPerfectParser() : new AutoDetectParser();
	    	Metadata metadata = new Metadata();
	    	if (contentType != null && !contentType.isEmpty()) {
	    		metadata.set("Content-Type", contentType);
	    	}
	    	BodyContentHandler handler = new BodyContentHandler(maxChars);
	    	parser.parse(bais, handler, metadata, new ParseContext());
			out = replaceSmartQuotes(handler.toString());

    	}
    	catch(Exception e) {
    		logger.error(e);
    		e.printStackTrace();
    	}
    	return out;
    }

	/// Normalizes Word/Tika-introduced "smart" typography to plain ASCII so downstream consumers that
	/// treat extracted text as a literal source-of-truth (PageIndexUtil's LLM-TOC verbatim startMarker
	/// location via String.indexOf, in particular) aren't defeated by punctuation an LLM naturally
	/// "cleans up" when it echoes text back. Previously only right-double/right-single quotes were
	/// normalized; left-single quotes (U+2018 - Word sometimes emits these for possessive apostrophes,
	/// e.g. "Duña‘s"), en/em dashes, and ellipsis are common in prose docx/pdf content and were
	/// passed through verbatim, silently breaking exact-substring marker lookups (see PageIndexUtil's
	/// buildLlmTocTree/locateMarker). All substitutions here except the ellipsis are 1:1 character
	/// replacements, so callers that rely on stable character offsets into the returned string are unaffected.
	public static String replaceSmartQuotes(String txt) {
		if(txt == null) {
			return txt;
		}
		return txt
			.replaceAll("[“”]", "\"")
			.replaceAll("[‘’]", "'")
			// Whole Unicode dash/hyphen family, not just en/em. In source order the class holds
			// U+2010 hyphen, U+2011 non-breaking hyphen, U+2012 figure dash, U+2013 en dash,
			// U+2014 em dash, U+2015 horizontal bar, U+2212 minus sign — the first three are
			// visually indistinguishable from an ASCII hyphen, so trust this list, not the glyphs.
			// U+2011 in particular is what LLMs emit in compounds ("gull-wing", "neon-lit"); it
			// reaches Stable Diffusion as a distinct CLIP token from the ASCII hyphen.
			.replaceAll("[‐‑‒–—―−]", "-")
			.replaceAll("…", "...")
			.replaceAll(" ", " ");
	}

	public static String readPDF(byte[] pdfBytes) {
		String output = null;
		PDDocument doc;
		try {
			doc = Loader.loadPDF(pdfBytes);
			output = replaceSmartQuotes(new PDFTextStripper().getText(doc));
		} catch (IOException e) {
			logger.error(e);
		}
		return output;
	}
	
	public static String readPDF(String path) {
		String output = null;
		PDDocument doc;
		try {
			doc = Loader.loadPDF(new File(path));
			output = replaceSmartQuotes(new PDFTextStripper().getText(doc));
		} catch (IOException e) {
			logger.error(e);
		}
		  
		return output;
	}
}
