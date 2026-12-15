package org.cote.accountmanager.olio.illustration;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.cote.accountmanager.schema.type.PbModelTaskEnumType;
import org.cote.accountmanager.schema.type.PbStrategyEnumType;
import org.cote.accountmanager.util.JSONUtil;

/// The immutable render plan of PictureBook V3 design §12: everything a renderer attempt needs,
/// resolved up front, serialised deterministically so it can be shown, hashed and persisted as an
/// artifact. A plan is immutable per attempt; {@link #withStrategy} and {@link #withCompiled} return
/// copies. The seed is deliberately not a plan field (it is an attempt property, recorded on the
/// image). Product-agnostic: no olio.picturebook, no model names, no DB.
///
/// Wire form: {@link #toJson()} serialises {@link #toMap()} through JSONUtil, whose mapper is
/// NON_EMPTY — nulls, empty strings, empty lists and empty maps are absent on the wire, and
/// {@link #fromJson} restores them as null / "" / empty. "Absent = null" for promptOverride.
public final class RenderPlan {

	public static final String PLAN_VERSION = "illustration/1";

	public static final String PURPOSE_PORTRAIT = "PORTRAIT";
	public static final String PURPOSE_LOCATION = "LOCATION";
	public static final String PURPOSE_SCENE = "SCENE";
	/// Cover-family purposes (V3 §40, P9-2): a composition of the book's own cast and locations rendered
	/// as a page-shaped image that is not a scene. They pick models like a scene (LOCATION / SCENE_DIRECT
	/// by strategy); what sets them apart is the optional {@link #getReserved() reserved} band.
	public static final String PURPOSE_COVER = "COVER";
	public static final String PURPOSE_TITLE_PAGE = "TITLE_PAGE";
	public static final String PURPOSE_CHAPTER_OPENER = "CHAPTER_OPENER";
	public static final String PURPOSE_SERIES_ART = "SERIES_ART";

	public static final String STAGE_BASE = "BASE";
	public static final String STAGE_UPSCALE = "UPSCALE";
	/// One actor's masked inpaint over the base (design §38.2); P5-1 runs it standalone, P5-2 wires it
	/// into the executor.
	public static final String STAGE_ACTOR_REGION = "ACTOR_REGION";
	/// The reserved title band's own masked pass (V3 §40, §24 I-4 / 236 i): BASE and the ACTOR_REGION passes render
	/// on the figure canvas (the canvas minus the band, so no figure can occupy it), then this pass paints the band
	/// over the padded image from the band prompt ({@code compiled.get(STAGE_TITLE_BAND)}: the setting, the style
	/// and the negative-space clause, no actors, no references). Planned only when the plan reserves a band.
	public static final String STAGE_TITLE_BAND = "TITLE_BAND";

	/// Actor roles. The five §12 roles (HERO, SUPPORTING, NAMED_BACKGROUND, EXTRA, CROWD) are the values
	/// olio.pb.sceneActor.role carries; FOREGROUND / BACKGROUND are the pre-P4-7 aliases, kept so plans
	/// written before the composition seam still round-trip. A plan with no role means FOREGROUND.
	public static final String ROLE_FOREGROUND = "FOREGROUND";
	public static final String ROLE_BACKGROUND = "BACKGROUND";
	public static final String ROLE_HERO = "HERO";
	public static final String ROLE_SUPPORTING = "SUPPORTING";
	public static final String ROLE_NAMED_BACKGROUND = "NAMED_BACKGROUND";
	public static final String ROLE_EXTRA = "EXTRA";
	public static final String ROLE_CROWD = "CROWD";

	public static final String PRIORITY_HIGH = "HIGH";
	public static final String PRIORITY_MEDIUM = "MEDIUM";
	public static final String PRIORITY_LOW = "LOW";

	private final String planVersion;
	private final String purpose;
	private final Canvas canvas;
	private final PresetValues preset;
	private final Style style;
	private final Map<String, Object> config;
	private final Location location;
	private final Camera camera;
	private final Box reserved;
	private final List<Actor> actors;
	private final List<Element> elements;
	private final Intent intent;
	private final Strategy strategy;
	private final Map<String, ModelPick> models;
	private final Map<String, CompiledPrompt> compiled;
	private final List<Degradation> degradations;
	private final Map<String, String> inputs;

	private RenderPlan(Builder b) {
		this.planVersion = PLAN_VERSION;
		this.purpose = b.purpose;
		this.canvas = b.canvas;
		this.preset = b.preset;
		this.style = b.style;
		this.config = Collections.unmodifiableMap(new LinkedHashMap<>(b.config));
		this.location = b.location;
		this.camera = b.camera;
		this.reserved = b.reserved;
		this.actors = Collections.unmodifiableList(new ArrayList<>(b.actors));
		this.elements = Collections.unmodifiableList(new ArrayList<>(b.elements));
		this.intent = (b.intent == null ? new Intent(null, false) : b.intent);
		this.strategy = b.strategy;
		this.models = Collections.unmodifiableMap(new LinkedHashMap<>(b.models));
		this.compiled = Collections.unmodifiableMap(new LinkedHashMap<>(b.compiled));
		this.degradations = Collections.unmodifiableList(new ArrayList<>(b.degradations));
		this.inputs = Collections.unmodifiableMap(new LinkedHashMap<>(b.inputs));
	}

	public String getPlanVersion() {
		return planVersion;
	}

	public String getPurpose() {
		return purpose;
	}

	public Canvas getCanvas() {
		return canvas;
	}

	public PresetValues getPreset() {
		return preset;
	}

	public Style getStyle() {
		return style;
	}

	public Map<String, Object> getConfig() {
		return config;
	}

	public Location getLocation() {
		return location;
	}

	public Camera getCamera() {
		return camera;
	}

	/// The region of the canvas reserved for typography (V3 §40 title-safe band): a cover's title band,
	/// top or bottom. Null for every plan that reserves nothing - scenes, portraits, locations and covers
	/// whose composition says NONE. When set, the plan builder has already clipped every actor and element
	/// box out of it ({@link Box#clip}) and the compilers add a never-dropped negative-space clause.
	public Box getReserved() {
		return reserved;
	}

	public List<Actor> getActors() {
		return actors;
	}

	public List<Element> getElements() {
		return elements;
	}

	public Intent getIntent() {
		return intent;
	}

	public Strategy getStrategy() {
		return strategy;
	}

	public Map<String, ModelPick> getModels() {
		return models;
	}

	public Map<String, CompiledPrompt> getCompiled() {
		return compiled;
	}

	/// The compiled-map key for a per-actor stage pass ("ACTOR_REGION#<actorId>"); a stage kind alone
	/// (BASE, UPSCALE) is its own key.
	public static String actorStageKey(String stage, String actorId) {
		if(actorId == null || actorId.isBlank()) {
			return stage;
		}
		return stage + "#" + actorId;
	}

	/// The prefix every per-actor key of a stage shares ("ACTOR_REGION#"); the actor id is what follows it.
	/// §24 I-8: the one place the separator lives, so a seed lookup that strips the prefix from a stage
	/// label recovers the bare actor id (`actorStageKey(stage, "")` returns the stage alone, without `#`).
	public static String actorStagePrefix(String stage) {
		return stage + "#";
	}

	/// The prompt compiled for one actor's pass of a stage (P5-2: ACTOR_REGION#<actorId>), or null when
	/// none was compiled for that actor.
	public CompiledPrompt compiledForActor(String stage, String actorId) {
		return compiled.get(actorStageKey(stage, actorId));
	}

	public List<Degradation> getDegradations() {
		return degradations;
	}

	public Map<String, String> getInputs() {
		return inputs;
	}

	/// One line for the plan DTO and the node describe map (§12 planSummary): "N characters: R referenced,
	/// T text" plus ", U unresolved" when any ACTOR_UNRESOLVED degradation is recorded; "no characters"
	/// for an empty actor list. Unresolved actors are counted among the text actors (they render from the
	/// row's text) and again in U, so R + T == N always.
	public String actorSummary() {
		int n = actors.size();
		if(n == 0) {
			return "no characters";
		}
		int referenced = 0;
		for(Actor a : actors) {
			if(a.isReferenced()) {
				referenced++;
			}
		}
		int unresolved = 0;
		for(Degradation d : degradations) {
			if(Degradation.ACTOR_UNRESOLVED.equals(d.getCode())) {
				unresolved++;
			}
		}
		StringBuilder sb = new StringBuilder();
		sb.append(n).append(" characters: ").append(referenced).append(" referenced, ").append(n - referenced).append(" text");
		if(unresolved > 0) {
			sb.append(", ").append(unresolved).append(" unresolved");
		}
		return sb.toString();
	}

	/// The model pick a stage renders with. TEXT_ONLY and the Phase 2 strategies render the BASE
	/// stage with the location pick (the scene stand-in is the landscape path, §6.C 156 e) unless
	/// the purpose is PORTRAIT; DIRECT_REFERENCE and SEQUENTIAL_INPAINT render BASE with the
	/// sceneDirect pick; ACTOR_REGION uses the inpaint pick when one was resolved and otherwise the
	/// BASE pick (same family; the executor records a MODEL_SUBSTITUTED degradation); UPSCALE uses
	/// the upscale pick when one was resolved and otherwise the BASE pick. Null when the plan
	/// carries no pick for the task.
	public ModelPick pickForStage(String stage) {
		if(STAGE_UPSCALE.equals(stage)) {
			ModelPick up = models.get(ModelTaskKeys.key(PbModelTaskEnumType.UPSCALE));
			if(up != null) {
				return up;
			}
		}
		if(STAGE_ACTOR_REGION.equals(stage)) {
			ModelPick ip = models.get(ModelTaskKeys.key(PbModelTaskEnumType.INPAINT));
			if(ip != null && ip.isResolved()) {
				return ip;
			}
		}
		PbModelTaskEnumType task;
		if(strategy != null && (strategy.getName() == PbStrategyEnumType.DIRECT_REFERENCE || strategy.getName() == PbStrategyEnumType.SEQUENTIAL_INPAINT)) {
			task = PbModelTaskEnumType.SCENE_DIRECT;
		}
		else if(PURPOSE_PORTRAIT.equals(purpose)) {
			task = PbModelTaskEnumType.PORTRAIT;
		}
		else {
			task = PbModelTaskEnumType.LOCATION;
		}
		return models.get(ModelTaskKeys.key(task));
	}

	/// Copy with the strategy set and the selector's degradations appended.
	public RenderPlan withStrategy(Strategy strategy, List<Degradation> added) {
		Builder b = toBuilder();
		b.strategy = strategy;
		if(added != null) {
			b.degradations.addAll(added);
		}
		return b.build();
	}

	/// Copy with the preset replaced. Used after strategy selection when the pick that renders BASE
	/// (pickForStage(STAGE_BASE)) belongs to a different family than the pick the preset's step count
	/// was taken from — a FLUX.2 DIRECT_REFERENCE render stepped with an SDXL step count ran 20 steps
	/// at ~63 s/step (P10-C 3, §6.C 265).
	public RenderPlan withPreset(PresetValues preset) {
		Builder b = toBuilder();
		b.preset = preset;
		return b.build();
	}

	/// Copy with degradations appended that arose outside strategy selection and compilation (P4-4: a
	/// composition written lazily by the render itself, COMPOSED_OUT_OF_ORDER).
	public RenderPlan withDegradations(List<Degradation> added) {
		Builder b = toBuilder();
		if(added != null) {
			b.degradations.addAll(added);
		}
		return b.build();
	}

	/// Copy with the compiled prompts replaced and the compiler's degradations appended.
	public RenderPlan withCompiled(Map<String, CompiledPrompt> compiled, List<Degradation> added) {
		Builder b = toBuilder();
		b.compiled = new LinkedHashMap<>();
		if(compiled != null) {
			b.compiled.putAll(compiled);
		}
		if(added != null) {
			b.degradations.addAll(added);
		}
		return b.build();
	}

	/// Copy with the reserved band replaced (null drops it). The BASE prompt of a plan that reserves a band is
	/// compiled on the {@code withReserved(null)} copy (§24 I-4): BASE renders on the figure canvas, where the band
	/// does not exist, so the negative-space clause would only push the figure further down a frame it no longer
	/// shares with the title. The plan itself keeps the band.
	public RenderPlan withReserved(Box reserved) {
		Builder b = toBuilder();
		b.reserved = reserved;
		return b.build();
	}

	/// Copy that describes only the reserved band's surroundings, for the TITLE_BAND prompt (§24 I-4): no actors,
	/// no elements, the location by its text alone (its render reference is dropped - the pass sends no images but
	/// the init image and the mask, so the prompt must not count one), and the band kept so the compilers speak the
	/// negative-space clause. Strategy, picks, style, config, camera and intent are the plan's, so the pass compiles
	/// with the family and negative BASE renders with.
	public RenderPlan forReservedBand() {
		Builder b = toBuilder();
		b.actors = new ArrayList<>();
		b.elements = new ArrayList<>();
		if(location != null) {
			b.location = new Location(location.getLocationId(), location.getVariantId(), location.getRevisionHash(), null, location.getDescription());
		}
		b.compiled = new LinkedHashMap<>();
		return b.build();
	}

	private Builder toBuilder() {
		Builder b = new Builder();
		b.purpose = purpose;
		b.canvas = canvas;
		b.preset = preset;
		b.style = style;
		b.config = new LinkedHashMap<>(config);
		b.location = location;
		b.camera = camera;
		b.reserved = reserved;
		b.actors = new ArrayList<>(actors);
		b.elements = new ArrayList<>(elements);
		b.intent = intent;
		b.strategy = strategy;
		b.models = new LinkedHashMap<>(models);
		b.compiled = new LinkedHashMap<>(compiled);
		b.degradations = new ArrayList<>(degradations);
		b.inputs = new LinkedHashMap<>(inputs);
		return b;
	}

	/// Deterministic map form: fixed insertion order, so equal plans serialise to equal JSON.
	public Map<String, Object> toMap() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("planVersion", planVersion);
		m.put("purpose", purpose);
		m.put("canvas", canvas == null ? null : canvas.toMap());
		m.put("preset", preset == null ? null : preset.toMap());
		m.put("style", style == null ? null : style.toMap());
		m.put("config", new LinkedHashMap<>(config));
		m.put("location", location == null ? null : location.toMap());
		m.put("camera", camera == null ? null : camera.toMap());
		m.put("reserved", reserved == null ? null : reserved.toMap());
		List<Object> al = new ArrayList<>();
		for(Actor a : actors) {
			al.add(a.toMap());
		}
		m.put("actors", al);
		List<Object> el = new ArrayList<>();
		for(Element e : elements) {
			el.add(e.toMap());
		}
		m.put("elements", el);
		m.put("intent", intent.toMap());
		m.put("strategy", strategy == null ? null : strategy.toMap());
		Map<String, Object> mm = new LinkedHashMap<>();
		for(Map.Entry<String, ModelPick> e : models.entrySet()) {
			mm.put(e.getKey(), e.getValue().toMap());
		}
		m.put("models", mm);
		Map<String, Object> cm = new LinkedHashMap<>();
		for(Map.Entry<String, CompiledPrompt> e : compiled.entrySet()) {
			cm.put(e.getKey(), e.getValue().toMap());
		}
		m.put("compiled", cm);
		List<Object> dl = new ArrayList<>();
		for(Degradation d : degradations) {
			dl.add(d.toMap());
		}
		m.put("degradations", dl);
		m.put("inputs", new LinkedHashMap<>(inputs));
		return m;
	}

	/// Compact JSON of {@link #toMap()}; the form that is hashed and persisted.
	public String toJson() {
		return JSONUtil.exportObject(toMap(), null, true, false);
	}

	/// SHA-256 hex of {@link #toJson()}.
	public String contentHash() {
		return sha256Hex(toJson());
	}

	public static RenderPlan fromJson(String json) {
		if(json == null || json.isBlank()) {
			return null;
		}
		@SuppressWarnings("unchecked")
		Map<String, Object> m = JSONUtil.importObject(json, LinkedHashMap.class);
		if(m == null) {
			return null;
		}
		return fromMap(m);
	}

	public static RenderPlan fromMap(Map<?, ?> m) {
		Builder b = builder();
		b.purpose = str(m, "purpose");
		b.canvas = Canvas.fromMap(mapOf(m, "canvas"));
		b.preset = PresetValues.fromMap(mapOf(m, "preset"));
		b.style = Style.fromMap(mapOf(m, "style"));
		Map<?, ?> cfg = mapOf(m, "config");
		if(cfg != null) {
			for(Map.Entry<?, ?> e : cfg.entrySet()) {
				b.config.put(String.valueOf(e.getKey()), e.getValue());
			}
		}
		b.location = Location.fromMap(mapOf(m, "location"));
		b.camera = Camera.fromMap(mapOf(m, "camera"));
		b.reserved = Box.fromMap(mapOf(m, "reserved"));
		for(Map<?, ?> a : listOfMaps(m, "actors")) {
			b.actors.add(Actor.fromMap(a));
		}
		for(Map<?, ?> e : listOfMaps(m, "elements")) {
			b.elements.add(Element.fromMap(e));
		}
		b.intent = Intent.fromMap(mapOf(m, "intent"));
		b.strategy = Strategy.fromMap(mapOf(m, "strategy"));
		Map<?, ?> models = mapOf(m, "models");
		if(models != null) {
			for(Map.Entry<?, ?> e : models.entrySet()) {
				if(e.getValue() instanceof Map) {
					b.models.put(String.valueOf(e.getKey()), ModelPick.fromMap((Map<?, ?>) e.getValue()));
				}
			}
		}
		Map<?, ?> compiled = mapOf(m, "compiled");
		if(compiled != null) {
			for(Map.Entry<?, ?> e : compiled.entrySet()) {
				if(e.getValue() instanceof Map) {
					b.compiled.put(String.valueOf(e.getKey()), CompiledPrompt.fromMap((Map<?, ?>) e.getValue()));
				}
			}
		}
		for(Map<?, ?> d : listOfMaps(m, "degradations")) {
			b.degradations.add(Degradation.fromMap(d));
		}
		Map<?, ?> inputs = mapOf(m, "inputs");
		if(inputs != null) {
			for(Map.Entry<?, ?> e : inputs.entrySet()) {
				b.inputs.put(String.valueOf(e.getKey()), e.getValue() == null ? null : String.valueOf(e.getValue()));
			}
		}
		return b.build();
	}

	public static Builder builder() {
		return new Builder();
	}

	public static final class Builder {
		private String purpose;
		private Canvas canvas;
		private PresetValues preset;
		private Style style;
		private Map<String, Object> config = new LinkedHashMap<>();
		private Location location;
		private Camera camera;
		private Box reserved;
		private List<Actor> actors = new ArrayList<>();
		private List<Element> elements = new ArrayList<>();
		private Intent intent;
		private Strategy strategy;
		private Map<String, ModelPick> models = new LinkedHashMap<>();
		private Map<String, CompiledPrompt> compiled = new LinkedHashMap<>();
		private List<Degradation> degradations = new ArrayList<>();
		private Map<String, String> inputs = new LinkedHashMap<>();

		private Builder() { }

		public Builder purpose(String purpose) {
			this.purpose = purpose;
			return this;
		}

		public Builder canvas(Canvas canvas) {
			this.canvas = canvas;
			return this;
		}

		public Builder preset(PresetValues preset) {
			this.preset = preset;
			return this;
		}

		public Builder style(Style style) {
			this.style = style;
			return this;
		}

		public Builder config(Map<String, Object> config) {
			this.config = new LinkedHashMap<>();
			if(config != null) {
				this.config.putAll(config);
			}
			return this;
		}

		public Builder location(Location location) {
			this.location = location;
			return this;
		}

		public Builder camera(Camera camera) {
			this.camera = camera;
			return this;
		}

		/// The canvas region reserved for typography (see {@link RenderPlan#getReserved()}); null reserves nothing.
		public Builder reserved(Box reserved) {
			this.reserved = reserved;
			return this;
		}

		public Builder actor(Actor actor) {
			if(actor != null) {
				this.actors.add(actor);
			}
			return this;
		}

		public Builder actors(List<Actor> actors) {
			this.actors = new ArrayList<>();
			if(actors != null) {
				this.actors.addAll(actors);
			}
			return this;
		}

		public Builder element(Element element) {
			if(element != null) {
				this.elements.add(element);
			}
			return this;
		}

		public Builder elements(List<Element> elements) {
			this.elements = new ArrayList<>();
			if(elements != null) {
				this.elements.addAll(elements);
			}
			return this;
		}

		public Builder intent(Intent intent) {
			this.intent = intent;
			return this;
		}

		public Builder strategy(Strategy strategy) {
			this.strategy = strategy;
			return this;
		}

		public Builder model(ModelPick pick) {
			if(pick != null) {
				String key = ModelTaskKeys.key(pick.getTask());
				this.models.put(key == null ? "unknown" : key, pick);
			}
			return this;
		}

		public Builder compiled(String stage, CompiledPrompt prompt) {
			if(stage != null && prompt != null) {
				this.compiled.put(stage, prompt);
			}
			return this;
		}

		public Builder degradation(Degradation d) {
			if(d != null) {
				this.degradations.add(d);
			}
			return this;
		}

		/**
		 * Record the revision/ref hash of one input the plan was built from, keyed by binding role (V3 §12
		 * {@code inputs}). Keys in use: {@code location} (the scene's {@code olio.pb.location}, binding role
		 * {@code location} ordinal 0) and {@code locationVariant} (its {@code olio.pb.locationVariant} - the
		 * executor binds it under role {@code location} ordinal 1, so this key names that binding, not a role
		 * of its own). A null hash is kept: it says the input was named but not readable when the plan was
		 * built, which is what the node's binding records too. Null values are dropped from the JSON form.
		 */
		public Builder input(String role, String hash) {
			if(role != null) {
				this.inputs.put(role, hash);
			}
			return this;
		}

		public RenderPlan build() {
			return new RenderPlan(this);
		}
	}

	// ---- nested value types ------------------------------------------------------------------

	public static final class Canvas {
		private final int width;
		private final int height;

		public Canvas(int width, int height) {
			this.width = width;
			this.height = height;
		}

		public int getWidth() {
			return width;
		}

		public int getHeight() {
			return height;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("width", width);
			m.put("height", height);
			return m;
		}

		static Canvas fromMap(Map<?, ?> m) {
			if(m == null) {
				return null;
			}
			return new Canvas(intOf(m, "width", 0), intOf(m, "height", 0));
		}

		@Override
		public String toString() {
			return width + "x" + height;
		}
	}

	public static final class PresetValues {
		private final String preset;
		private final int steps;
		private final int variants;
		private final boolean upscale;
		private final String qa;

		public PresetValues(String preset, int steps, int variants, boolean upscale, String qa) {
			this.preset = preset;
			this.steps = steps;
			this.variants = variants;
			this.upscale = upscale;
			this.qa = qa;
		}

		public String getPreset() {
			return preset;
		}

		public int getSteps() {
			return steps;
		}

		public int getVariants() {
			return variants;
		}

		public boolean isUpscale() {
			return upscale;
		}

		public String getQa() {
			return qa;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("preset", preset);
			m.put("steps", steps);
			m.put("variants", variants);
			m.put("upscale", upscale);
			m.put("qa", qa);
			return m;
		}

		static PresetValues fromMap(Map<?, ?> m) {
			if(m == null) {
				return null;
			}
			return new PresetValues(str(m, "preset"), intOf(m, "steps", 0), intOf(m, "variants", 0), boolOf(m, "upscale"), str(m, "qa"));
		}
	}

	public static final class Style {
		private final String styleObjectId;
		private final String revisionHash;
		private final String description;
		private final String exclusions;
		private final String palette;
		private final boolean photoreal;
		private final List<String> refs;

		public Style(String styleObjectId, String revisionHash, String description, String exclusions, String palette, boolean photoreal, List<String> refs) {
			this.styleObjectId = styleObjectId;
			this.revisionHash = revisionHash;
			this.description = description;
			this.exclusions = exclusions;
			this.palette = palette;
			this.photoreal = photoreal;
			this.refs = Collections.unmodifiableList(refs == null ? new ArrayList<>() : new ArrayList<>(refs));
		}

		public String getStyleObjectId() {
			return styleObjectId;
		}

		public String getRevisionHash() {
			return revisionHash;
		}

		public String getDescription() {
			return description;
		}

		public String getExclusions() {
			return exclusions;
		}

		public String getPalette() {
			return palette;
		}

		public boolean isPhotoreal() {
			return photoreal;
		}

		public List<String> getRefs() {
			return refs;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("styleObjectId", styleObjectId);
			m.put("revisionHash", revisionHash);
			m.put("description", description);
			m.put("exclusions", exclusions);
			m.put("palette", palette);
			m.put("photoreal", photoreal);
			m.put("refs", new ArrayList<>(refs));
			return m;
		}

		static Style fromMap(Map<?, ?> m) {
			if(m == null) {
				return null;
			}
			return new Style(str(m, "styleObjectId"), str(m, "revisionHash"), str(m, "description"), str(m, "exclusions"), str(m, "palette"), boolOf(m, "photoreal"), strings(m, "refs"));
		}
	}

	/// A normalised placement box (V3 §12): fractions of the canvas, 0..1, origin top-left.
	public static final class Box {
		private final double x;
		private final double y;
		private final double w;
		private final double h;

		public Box(double x, double y, double w, double h) {
			this.x = x;
			this.y = y;
			this.w = w;
			this.h = h;
		}

		public double getX() {
			return x;
		}

		public double getY() {
			return y;
		}

		public double getW() {
			return w;
		}

		public double getH() {
			return h;
		}

		/// A full-width band {@code height} tall along the top edge (V3 §40 title-safe band).
		public static Box topBand(double height) {
			return new Box(0.0, 0.0, 1.0, height);
		}

		/// A full-width band {@code height} tall along the bottom edge.
		public static Box bottomBand(double height) {
			return new Box(0.0, 1.0 - height, 1.0, height);
		}

		/// True when this band hugs the top edge of the canvas (y == 0); a reserved band that is not top is bottom.
		public boolean isTop() {
			return y <= 0.0;
		}

		/**
		 * This box with the horizontal band {@code band} cut out of it: the box is moved and shrunk along y so it
		 * no longer overlaps the band, keeping x and w. A box wholly inside the band keeps its height and is pushed
		 * to the band's near edge. The band is treated as full-width (a title band), so x never changes. Returns
		 * {@code this} when the band is null, has no height, or does not overlap.
		 */
		public Box clip(Box band) {
			if(band == null || band.h <= 0.0 || h <= 0.0) {
				return this;
			}
			double bTop = band.y;
			double bBottom = band.y + band.h;
			double top = y;
			double bottom = y + h;
			if(bottom <= bTop || top >= bBottom) {
				return this;
			}
			if(band.isTop()) {
				// band along the top: push the box down to the band's lower edge, shrink if it would leave the canvas
				double ny = bBottom;
				double nh = Math.min(h, Math.max(0.0, 1.0 - ny));
				return new Box(x, ny, w, nh);
			}
			// band along the bottom: slide the box up so it ends at the band's upper edge, shrink if it would leave the canvas
			double ny = Math.max(0.0, bTop - h);
			double nh = Math.max(0.0, bTop - ny);
			return new Box(x, ny, w, nh);
		}

		/**
		 * This full-frame box expressed in the figure canvas: the canvas with the full-width {@code band} removed
		 * (§24 I-4). x and w are unchanged; y and h are rescaled by {@code 1 - band.h}, and for a top band y is first
		 * moved up by the band's height. A box the band was already clipped out of ({@link #clip}) lands wholly inside
		 * 0..1; one that still overlaps the band is clipped first. Returns {@code this} when the band is null, has no
		 * height, or would leave no canvas.
		 */
		public Box inFigureCanvas(Box band) {
			if(band == null || band.h <= 0.0 || band.h >= 1.0) {
				return this;
			}
			Box c = clip(band);
			double f = band.h;
			double ny = (band.isTop() ? (c.y - f) : c.y) / (1.0 - f);
			double nh = c.h / (1.0 - f);
			ny = Math.max(0.0, Math.min(1.0, ny));
			nh = Math.max(0.0, Math.min(1.0 - ny, nh));
			return new Box(c.x, ny, c.w, nh);
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("x", x);
			m.put("y", y);
			m.put("w", w);
			m.put("h", h);
			return m;
		}

		static Box fromMap(Map<?, ?> m) {
			if(m == null) {
				return null;
			}
			return new Box(doubleOf(m, "x", 0.0), doubleOf(m, "y", 0.0), doubleOf(m, "w", 0.0), doubleOf(m, "h", 0.0));
		}
	}

	/// What an actor wears in this plan (§12 actor.outfit): the olio.apparel objectId the row pinned or the
	/// resolver chose, its text, and the approved outfit-reference artifact when one exists.
	public static final class Outfit {
		private final String apparelId;
		private final String text;
		private final String refArtifactId;

		public Outfit(String apparelId, String text, String refArtifactId) {
			this.apparelId = apparelId;
			this.text = text;
			this.refArtifactId = refArtifactId;
		}

		public String getApparelId() {
			return apparelId;
		}

		public String getText() {
			return text;
		}

		public String getRefArtifactId() {
			return refArtifactId;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("apparelId", apparelId);
			m.put("text", text);
			m.put("refArtifactId", refArtifactId);
			return m;
		}

		static Outfit fromMap(Map<?, ?> m) {
			if(m == null) {
				return null;
			}
			return new Outfit(str(m, "apparelId"), str(m, "text"), str(m, "refArtifactId"));
		}
	}

	/// Who an actor is (§12 actor.identity): the approved portrait / full-body artifacts the renderer may
	/// bind as references, and the text the prompt falls back to (or uses alongside them).
	public static final class Identity {
		private final String portraitArtifactId;
		private final String fullbodyArtifactId;
		private final String text;

		public Identity(String portraitArtifactId, String fullbodyArtifactId, String text) {
			this.portraitArtifactId = portraitArtifactId;
			this.fullbodyArtifactId = fullbodyArtifactId;
			this.text = text;
		}

		public String getPortraitArtifactId() {
			return portraitArtifactId;
		}

		public String getFullbodyArtifactId() {
			return fullbodyArtifactId;
		}

		public String getText() {
			return text;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("portraitArtifactId", portraitArtifactId);
			m.put("fullbodyArtifactId", fullbodyArtifactId);
			m.put("text", text);
			return m;
		}

		static Identity fromMap(Map<?, ?> m) {
			if(m == null) {
				return null;
			}
			return new Identity(str(m, "portraitArtifactId"), str(m, "fullbodyArtifactId"), str(m, "text"));
		}
	}

	/// One staged character (§12 actors[]). {@code actorId} is the olio.pb.sceneActor row's objectId (or,
	/// for a plan built without a composition, whatever the caller keyed the actor by); {@code characterId}
	/// the olio.charPerson it stages, null for a text-only extra/crowd row. {@code referenced} is the
	/// selector-independent fact "this plan carries a reference for the actor" and is always written.
	///
	/// Wire shape: the P4-7 fields only. The pre-P4-7 top-level {@code description} is read by
	/// {@link #fromMap} into identity.text and never written back, so a legacy plan round-trips to the new
	/// shape once and is stable from then on.
	public static final class Actor {
		private final String actorId;
		private final String characterId;
		private final String name;
		private final String role;
		private final int priority;
		private final Box box;
		private final int depth;
		private final String pose;
		private final String expression;
		private final String action;
		private final String facing;
		private final Outfit outfit;
		private final Identity identity;
		private final String policy;
		private final boolean referenced;
		private final String referenceStage;
		/// How many figures a text (extra / crowd) row stands for: the olio.pb.sceneActor count. 0 = not known
		/// (a legacy row, a character row, a plan built without a composition); written only when known.
		private final int count;

		public Actor(String actorId, String name, String role, String description, boolean referenced) {
			this(new Builder(actorId).name(name).role(role).identity(description == null ? null : new Identity(null, null, description)).referenced(referenced));
		}

		private Actor(Builder b) {
			this.actorId = b.actorId;
			this.characterId = b.characterId;
			this.name = b.name;
			this.role = (b.role == null ? ROLE_FOREGROUND : b.role);
			this.priority = b.priority;
			this.box = b.box;
			this.depth = b.depth;
			this.pose = b.pose;
			this.expression = b.expression;
			this.action = b.action;
			this.facing = b.facing;
			this.outfit = b.outfit;
			this.identity = b.identity;
			this.policy = b.policy;
			this.referenced = b.referenced;
			/// a referenced actor with no stage named is a pre-P5-2 plan: its reference went into BASE
			this.referenceStage = (b.referenced && b.referenceStage == null ? STAGE_BASE : b.referenceStage);
			this.count = Math.max(0, b.count);
		}

		/// The figure count of a text row; 0 when not known. See the field.
		public int getCount() {
			return count;
		}

		public String getActorId() {
			return actorId;
		}

		public String getCharacterId() {
			return characterId;
		}

		public String getName() {
			return name;
		}

		public String getRole() {
			return role;
		}

		/// Foreground = any role but the background ones (BACKGROUND, NAMED_BACKGROUND, EXTRA, CROWD).
		public boolean isForeground() {
			return !(ROLE_BACKGROUND.equals(role) || ROLE_NAMED_BACKGROUND.equals(role) || ROLE_EXTRA.equals(role) || ROLE_CROWD.equals(role));
		}

		public int getPriority() {
			return priority;
		}

		public Box getBox() {
			return box;
		}

		public int getDepth() {
			return depth;
		}

		public String getPose() {
			return pose;
		}

		public String getExpression() {
			return expression;
		}

		public String getAction() {
			return action;
		}

		public String getFacing() {
			return facing;
		}

		public Outfit getOutfit() {
			return outfit;
		}

		public Identity getIdentity() {
			return identity;
		}

		public String getPolicy() {
			return policy;
		}

		/// identity.text verbatim (the pre-P4-7 accessor; compilers still read the actor's text through it).
		public String getDescription() {
			return identity == null ? null : identity.text;
		}

		public boolean isReferenced() {
			return referenced;
		}

		/// The stage this actor's portrait is sent as a reference on: STAGE_BASE (a reference slot in
		/// the base render) or STAGE_ACTOR_REGION (its own masked pass, P5-2); null when the actor is
		/// rendered from text only.
		public String getReferenceStage() {
			return referenceStage;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("actorId", actorId);
			m.put("characterId", characterId);
			m.put("name", name);
			m.put("role", role);
			m.put("priority", priority);
			m.put("box", box == null ? null : box.toMap());
			m.put("depth", depth);
			m.put("pose", pose);
			m.put("expression", expression);
			m.put("action", action);
			m.put("facing", facing);
			m.put("outfit", outfit == null ? null : outfit.toMap());
			m.put("identity", identity == null ? null : identity.toMap());
			m.put("policy", policy);
			m.put("referenced", referenced);
			m.put("referenceStage", referenceStage);
			if(count > 0) {
				m.put("count", count);
			}
			return m;
		}

		static Actor fromMap(Map<?, ?> m) {
			Builder b = new Builder(str(m, "actorId"))
				.characterId(str(m, "characterId"))
				.name(str(m, "name"))
				.role(str(m, "role"))
				.priority(intOf(m, "priority", 0))
				.box(Box.fromMap(mapOf(m, "box")))
				.depth(intOf(m, "depth", 0))
				.pose(str(m, "pose"))
				.expression(str(m, "expression"))
				.action(str(m, "action"))
				.facing(str(m, "facing"))
				.outfit(Outfit.fromMap(mapOf(m, "outfit")))
				.policy(str(m, "policy"))
				.referenced(boolOf(m, "referenced"))
				.referenceStage(str(m, "referenceStage"))
				.count(intOf(m, "count", 0));
			Identity identity = Identity.fromMap(mapOf(m, "identity"));
			if(identity == null) {
				String legacy = str(m, "description");
				if(legacy != null) {
					identity = new Identity(null, null, legacy);
				}
			}
			return b.identity(identity).build();
		}

		public static final class Builder {
			private final String actorId;
			private String characterId;
			private String name;
			private String role;
			private int priority;
			private Box box;
			private int depth;
			private String pose;
			private String expression;
			private String action;
			private String facing;
			private Outfit outfit;
			private Identity identity;
			private String policy;
			private boolean referenced;
			private String referenceStage;
			private int count;

			public Builder(String actorId) {
				this.actorId = actorId;
			}

			/// The figure count of a text row; 0 (the default) = not known.
			public Builder count(int count) {
				this.count = count;
				return this;
			}

			public Builder characterId(String characterId) {
				this.characterId = characterId;
				return this;
			}

			public Builder name(String name) {
				this.name = name;
				return this;
			}

			public Builder role(String role) {
				this.role = role;
				return this;
			}

			public Builder priority(int priority) {
				this.priority = priority;
				return this;
			}

			public Builder box(Box box) {
				this.box = box;
				return this;
			}

			public Builder depth(int depth) {
				this.depth = depth;
				return this;
			}

			public Builder pose(String pose) {
				this.pose = pose;
				return this;
			}

			public Builder expression(String expression) {
				this.expression = expression;
				return this;
			}

			public Builder action(String action) {
				this.action = action;
				return this;
			}

			public Builder facing(String facing) {
				this.facing = facing;
				return this;
			}

			public Builder outfit(Outfit outfit) {
				this.outfit = outfit;
				return this;
			}

			public Builder identity(Identity identity) {
				this.identity = identity;
				return this;
			}

			public Builder policy(String policy) {
				this.policy = policy;
				return this;
			}

			public Builder referenced(boolean referenced) {
				this.referenced = referenced;
				return this;
			}

			/// STAGE_BASE | STAGE_ACTOR_REGION | null; a referenced actor left null reads as BASE.
			public Builder referenceStage(String referenceStage) {
				this.referenceStage = referenceStage;
				return this;
			}

			public Actor build() {
				return new Actor(this);
			}
		}
	}

	/// One staged non-character element (§12 elements[]). {@code importance} is the olio.pb.sceneElement
	/// importance (HIGH / MEDIUM / LOW); {@link #getPriority()} is its pre-P4-7 name and reads the same
	/// value. Wire shape writes {@code importance} only; {@link #fromMap} reads {@code importance} and falls
	/// back to the legacy {@code priority} key.
	public static final class Element {
		private final String type;
		private final String name;
		private final String description;
		private final Box box;
		private final int depth;
		private final String importance;
		private final String itemId;

		public Element(String name, String priority, String description) {
			this(null, name, description, null, 0, priority, null);
		}

		public Element(String type, String name, String description, Box box, int depth, String importance, String itemId) {
			this.type = type;
			this.name = name;
			this.description = description;
			this.box = box;
			this.depth = depth;
			this.importance = (importance == null ? PRIORITY_MEDIUM : importance);
			this.itemId = itemId;
		}

		public String getType() {
			return type;
		}

		public String getName() {
			return name;
		}

		public String getPriority() {
			return importance;
		}

		public String getImportance() {
			return importance;
		}

		public String getDescription() {
			return description;
		}

		public Box getBox() {
			return box;
		}

		public int getDepth() {
			return depth;
		}

		public String getItemId() {
			return itemId;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("type", type);
			m.put("name", name);
			m.put("description", description);
			m.put("box", box == null ? null : box.toMap());
			m.put("depth", depth);
			m.put("importance", importance);
			m.put("itemId", itemId);
			return m;
		}

		static Element fromMap(Map<?, ?> m) {
			String importance = str(m, "importance");
			if(importance == null) {
				importance = str(m, "priority");
			}
			return new Element(str(m, "type"), str(m, "name"), str(m, "description"), Box.fromMap(mapOf(m, "box")), intOf(m, "depth", 0), importance, str(m, "itemId"));
		}
	}

	/**
	 * The setting of the plan (V3 §12). {@code locationId}/{@code variantId} are the objectIds of the bound
	 * {@code olio.pb.location}/{@code olio.pb.locationVariant} records (null when the scene names none),
	 * {@code revisionHash} is the location's watched-field hash as read for this plan, and
	 * {@code renderArtifactId} is the approved render the plan carries (variant's when a variant is named,
	 * else the location's; null → {@code LOCATION_TEXT_ONLY}). Null members are omitted from the JSON, so a
	 * plan with no location serialises exactly as it did before these fields existed.
	 */
	public static final class Location {
		private final String locationId;
		private final String variantId;
		private final String revisionHash;
		private final String renderArtifactId;
		private final String description;

		public Location(String locationId, String description) {
			this(locationId, null, null, null, description);
		}

		public Location(String locationId, String variantId, String revisionHash, String renderArtifactId, String description) {
			this.locationId = locationId;
			this.variantId = variantId;
			this.revisionHash = revisionHash;
			this.renderArtifactId = renderArtifactId;
			this.description = description;
		}

		public String getLocationId() {
			return locationId;
		}

		public String getVariantId() {
			return variantId;
		}

		public String getRevisionHash() {
			return revisionHash;
		}

		public String getRenderArtifactId() {
			return renderArtifactId;
		}

		public String getDescription() {
			return description;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("locationId", locationId);
			m.put("variantId", variantId);
			m.put("revisionHash", revisionHash);
			m.put("renderArtifactId", renderArtifactId);
			m.put("description", description);
			return m;
		}

		static Location fromMap(Map<?, ?> m) {
			if(m == null) {
				return null;
			}
			return new Location(str(m, "locationId"), str(m, "variantId"), str(m, "revisionHash"),
				str(m, "renderArtifactId"), str(m, "description"));
		}
	}

	public static final class Camera {
		private final String description;

		public Camera(String description) {
			this.description = description;
		}

		public String getDescription() {
			return description;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("description", description);
			return m;
		}

		static Camera fromMap(Map<?, ?> m) {
			if(m == null) {
				return null;
			}
			return new Camera(str(m, "description"));
		}
	}

	/// promptOverride null = none ("absent = null" on the wire); raw = no style append.
	public static final class Intent {
		private final String promptOverride;
		private final boolean raw;

		public Intent(String promptOverride, boolean raw) {
			this.promptOverride = promptOverride;
			this.raw = raw;
		}

		public String getPromptOverride() {
			return promptOverride;
		}

		public boolean isRaw() {
			return raw;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("promptOverride", promptOverride);
			m.put("raw", raw);
			return m;
		}

		static Intent fromMap(Map<?, ?> m) {
			if(m == null) {
				return new Intent(null, false);
			}
			return new Intent(str(m, "promptOverride"), boolOf(m, "raw"));
		}
	}

	public static final class Strategy {
		private final PbStrategyEnumType name;
		private final List<String> stages;
		private final String reason;

		public Strategy(PbStrategyEnumType name, List<String> stages, String reason) {
			this.name = (name == null ? PbStrategyEnumType.UNKNOWN : name);
			this.stages = Collections.unmodifiableList(stages == null ? new ArrayList<>() : new ArrayList<>(stages));
			this.reason = reason;
		}

		public PbStrategyEnumType getName() {
			return name;
		}

		public List<String> getStages() {
			return stages;
		}

		public String getReason() {
			return reason;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("name", name.name());
			m.put("stages", new ArrayList<>(stages));
			m.put("reason", reason);
			return m;
		}

		static Strategy fromMap(Map<?, ?> m) {
			if(m == null) {
				return null;
			}
			PbStrategyEnumType n = PbStrategyEnumType.UNKNOWN;
			String s = str(m, "name");
			if(s != null) {
				for(PbStrategyEnumType t : PbStrategyEnumType.values()) {
					if(t.name().equalsIgnoreCase(s)) {
						n = t;
						break;
					}
				}
			}
			return new Strategy(n, strings(m, "stages"), str(m, "reason"));
		}
	}

	/// The resolved checkpoint for one task, folded from a ModelResolver.Resolution: enough to show
	/// which tier won and why, without re-running the resolver.
	public static final class ModelPick {
		private final PbModelTaskEnumType task;
		private final String model;
		private final String family;
		private final String step;
		private final String reason;
		private final boolean degraded;
		private final List<Map<String, String>> candidates;

		public ModelPick(PbModelTaskEnumType task, String model, String family, String step, String reason, boolean degraded, List<Map<String, String>> candidates) {
			this.task = (task == null ? PbModelTaskEnumType.UNKNOWN : task);
			this.model = model;
			this.family = family;
			this.step = step;
			this.reason = reason;
			this.degraded = degraded;
			List<Map<String, String>> cl = new ArrayList<>();
			if(candidates != null) {
				for(Map<String, String> c : candidates) {
					cl.add(Collections.unmodifiableMap(new LinkedHashMap<>(c)));
				}
			}
			this.candidates = Collections.unmodifiableList(cl);
		}

		public PbModelTaskEnumType getTask() {
			return task;
		}

		public String getModel() {
			return model;
		}

		public String getFamily() {
			return family;
		}

		public String getStep() {
			return step;
		}

		public String getReason() {
			return reason;
		}

		public boolean isDegraded() {
			return degraded;
		}

		/// Same test as ModelResolver.Resolution.isResolved, folded through the JSON round trip: a model
		/// was chosen and the reason is OK. False for NO_CANDIDATE / INVENTORY_UNAVAILABLE picks, which
		/// carry no model and must be reported before any renderer call (P2-5).
		public boolean isResolved() {
			return model != null && !model.isBlank() && ModelResolver.Reason.OK.name().equals(reason);
		}

		public List<Map<String, String>> getCandidates() {
			return candidates;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("task", ModelTaskKeys.key(task));
			m.put("model", model);
			m.put("family", family);
			m.put("step", step);
			m.put("reason", reason);
			m.put("degraded", degraded);
			List<Object> cl = new ArrayList<>();
			for(Map<String, String> c : candidates) {
				cl.add(new LinkedHashMap<>(c));
			}
			m.put("candidates", cl);
			return m;
		}

		static ModelPick fromMap(Map<?, ?> m) {
			List<Map<String, String>> cl = new ArrayList<>();
			for(Map<?, ?> c : listOfMaps(m, "candidates")) {
				Map<String, String> cm = new LinkedHashMap<>();
				for(Map.Entry<?, ?> e : c.entrySet()) {
					cm.put(String.valueOf(e.getKey()), e.getValue() == null ? null : String.valueOf(e.getValue()));
				}
				cl.add(cm);
			}
			return new ModelPick(ModelTaskKeys.task(str(m, "task")), str(m, "model"), str(m, "family"), str(m, "step"), str(m, "reason"), boolOf(m, "degraded"), cl);
		}
	}

	/// A §19 degradation: recorded, never thrown. A degradation never stops the render.
	public static final class Degradation {
		public static final String ACTOR_TEXT_ONLY = "ACTOR_TEXT_ONLY";
		public static final String ACTOR_UNRESOLVED = "ACTOR_UNRESOLVED";
		public static final String ACTOR_FAILED = "ACTOR_FAILED";
		public static final String LOCATION_TEXT_ONLY = "LOCATION_TEXT_ONLY";
		public static final String MODEL_SUBSTITUTED = ModelResolver.DEGRADATION_MODEL_SUBSTITUTED;
		public static final String PROMPT_TRUNCATED = "PROMPT_TRUNCATED";
		public static final String QA_WARN = "QA_WARN";
		/// §17 (P8-1): visual QA judged a variant FAIL (a referenced foreground actor absent, fewer people than
		/// planned). Attempt-level and accepted by the veto set like QA_WARN: QA never blocks a render, it orders
		/// the attempt's variants for auto-approve and flags the image for review (ledger §6.C 220 c).
		public static final String QA_FAIL = "QA_FAIL";
		/// §17 (P8-1): no QA provider could run for this attempt (none reachable, or the provider threw), so the
		/// variants are unchecked. Accepted: an unchecked render is a render, not a failure (220 g).
		public static final String QA_UNAVAILABLE = "QA_UNAVAILABLE";
		/// §9.1: the render composed this scene itself because no composition existed; the scene was staged
		/// without the story-order context the compose job gives it. Re-compose in order to clear it.
		public static final String COMPOSED_OUT_OF_ORDER = "COMPOSED_OUT_OF_ORDER";
		/// §23 (P6-2): a variant after the first was not rendered - its BASE stage failed - so the attempt
		/// produced fewer finals than the preset planned. Vetoes auto-approve (the render fell short of its plan).
		public static final String VARIANT_FAILED = "VARIANT_FAILED";
		/// §23 (P6-2): the renderer reported no seed for variant 0, so the later variants rendered with random
		/// seeds rather than seed0 + i; every planned final still rendered. Accepted by auto-approve.
		public static final String VARIANT_SEED_UNKNOWN = "VARIANT_SEED_UNKNOWN";
		/// §24 I-3 (224 e): the preset planned an UPSCALE stage that the executor does not render yet (Phase 2
		/// renders BASE only), so the finals are at BASE resolution; every planned final still rendered. Accepted
		/// by auto-approve. Until 2026-11-14 the executor emitted this as a free-form {@code "upscale: ..."} entry,
		/// which the veto set treated as unknown and therefore vetoed every FINAL-preset attempt.
		public static final String UPSCALE_NOT_RENDERED = "UPSCALE_NOT_RENDERED";
		/// §24 I-4 (236 i): the plan reserved a title band but its TITLE_BAND pass did not run or failed (the family
		/// takes no mask / init image, the graph did not compile, the renderer failed), so the delivered image carries
		/// the band as the flat padding the pass would have painted over. The band is still clear of figures - BASE
		/// rendered on the figure canvas - but the image is not finished: vetoes auto-approve.
		public static final String TITLE_BAND_FAILED = "TITLE_BAND_FAILED";
		/// §22 (§24 I-8): a background-only regenerate was asked for, but the plan runs no ACTOR_REGION pass (the
		/// strategy has none, or the scene has no region actors), so "keep the actors" could not be honoured: the
		/// whole scene re-rendered with a new seed, actors included. Vetoes auto-approve - the user asked for one
		/// thing and got another, and must look.
		public static final String BACKGROUND_REGEN_NO_REGIONS = "BACKGROUND_REGEN_NO_REGIONS";
		/// §22 (§24 I-8): during a background-only regenerate, this actor's ACTOR_REGION pass rendered with a fresh
		/// seed because the selected final (or its stage artifacts) carried no reusable seed for the actor - a
		/// pre-I-8 render with no stage labels, or an actor added to the scene since. The actor still renders from
		/// its portrait reference on the new base; it is the same character, not the same pixels. Accepted.
		public static final String ACTOR_SEED_NEW = "ACTOR_SEED_NEW";

		/// Every code a plan can carry. Consumers that classify a degradation string by its prefix
		/// (PbArtifactUtil.autoApprove) treat anything outside this set as free-form and do not waive it.
		public static final Set<String> CODES = Set.of(ACTOR_TEXT_ONLY, ACTOR_UNRESOLVED, ACTOR_FAILED, LOCATION_TEXT_ONLY,
			MODEL_SUBSTITUTED, PROMPT_TRUNCATED, QA_WARN, QA_FAIL, QA_UNAVAILABLE, COMPOSED_OUT_OF_ORDER, VARIANT_FAILED,
			VARIANT_SEED_UNKNOWN, UPSCALE_NOT_RENDERED, TITLE_BAND_FAILED, BACKGROUND_REGEN_NO_REGIONS, ACTOR_SEED_NEW);

		public static boolean isKnownCode(String code) {
			return code != null && CODES.contains(code);
		}

		private final String code;
		private final String message;
		private final String actorId;
		private final String stage;

		public Degradation(String code, String message, String actorId, String stage) {
			this.code = code;
			this.message = message;
			this.actorId = actorId;
			this.stage = stage;
		}

		public String getCode() {
			return code;
		}

		public String getMessage() {
			return message;
		}

		public String getActorId() {
			return actorId;
		}

		public String getStage() {
			return stage;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("code", code);
			m.put("message", message);
			m.put("actorId", actorId);
			m.put("stage", stage);
			return m;
		}

		static Degradation fromMap(Map<?, ?> m) {
			return new Degradation(str(m, "code"), str(m, "message"), str(m, "actorId"), str(m, "stage"));
		}

		@Override
		public String toString() {
			return code + (stage != null ? "@" + stage : "") + (actorId != null ? "[" + actorId + "]" : "") + ": " + message;
		}
	}

	// ---- map helpers (package-private; also used by CompiledPrompt) ------------------------------

	static String str(Map<?, ?> m, String key) {
		if(m == null) {
			return null;
		}
		Object o = m.get(key);
		return (o == null ? null : String.valueOf(o));
	}

	static int intOf(Map<?, ?> m, String key, int def) {
		if(m == null) {
			return def;
		}
		Object o = m.get(key);
		if(o instanceof Number) {
			return ((Number) o).intValue();
		}
		if(o instanceof String) {
			try {
				return Integer.parseInt(((String) o).trim());
			}
			catch(NumberFormatException e) {
				return def;
			}
		}
		return def;
	}

	static double doubleOf(Map<?, ?> m, String key, double def) {
		if(m == null) {
			return def;
		}
		Object o = m.get(key);
		if(o instanceof Number) {
			return ((Number) o).doubleValue();
		}
		if(o instanceof String) {
			try {
				return Double.parseDouble(((String) o).trim());
			}
			catch(NumberFormatException e) {
				return def;
			}
		}
		return def;
	}

	static boolean boolOf(Map<?, ?> m, String key) {
		if(m == null) {
			return false;
		}
		Object o = m.get(key);
		if(o instanceof Boolean) {
			return (Boolean) o;
		}
		return o != null && Boolean.parseBoolean(String.valueOf(o));
	}

	static Map<?, ?> mapOf(Map<?, ?> m, String key) {
		if(m == null) {
			return null;
		}
		Object o = m.get(key);
		return (o instanceof Map ? (Map<?, ?>) o : null);
	}

	static List<Map<?, ?>> listOfMaps(Map<?, ?> m, String key) {
		List<Map<?, ?>> out = new ArrayList<>();
		if(m == null) {
			return out;
		}
		Object o = m.get(key);
		if(o instanceof List) {
			for(Object e : (List<?>) o) {
				if(e instanceof Map) {
					out.add((Map<?, ?>) e);
				}
			}
		}
		return out;
	}

	static List<String> strings(Map<?, ?> m, String key) {
		List<String> out = new ArrayList<>();
		if(m == null) {
			return out;
		}
		Object o = m.get(key);
		if(o instanceof List) {
			for(Object e : (List<?>) o) {
				if(e != null) {
					out.add(String.valueOf(e));
				}
			}
		}
		return out;
	}

	static String sha256Hex(String s) {
		if(s == null) {
			return null;
		}
		MessageDigest md;
		try {
			md = MessageDigest.getInstance("SHA-256");
		}
		catch(NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is unavailable: " + e.getMessage(), e);
		}
		byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
		StringBuilder sb = new StringBuilder(digest.length * 2);
		for(byte b : digest) {
			sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
		}
		return sb.toString();
	}

	@Override
	public String toString() {
		return toJson();
	}
}
