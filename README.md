# Lit Scoped Elements – WebStorm plugin

WebStorm support for [Open WC scoped elements](https://open-wc.org/docs/development/scoped-elements/) in Lit components.

## Features

```js
class MyCard extends ScopedElementsMixin(LitElement) {
  static scopedElements = { 'my-button': MyButton };   // Cmd+Click / Alt+F7 / Shift+F6 on the key

  render() {
    return html`
      <my-button @pressed=${this.onPress}>OK</my-button>   <!-- Cmd+Click: tag -> MyButton, @pressed -> dispatch -->
      <my-icon></my-icon>                                  <!-- warning: not declared in MyCard.scopedElements -->
    `;
  }
}
```

### Navigation
- **Tag → class**: Cmd/Ctrl+Click on `<my-button>` or `</my-button>` in an `` html`...` `` template opens the class
  registered in `scopedElements`. When no scoped registry has the tag, it opens the class registered globally with
  `customElements.define('my-button', …)` or `@customElement('my-button')`.
- **Key → templates**: Cmd/Ctrl+Click on a `scopedElements` key (`'my-button'`) lists the tags using it in the
  templates that entry applies to. Cmd+Click on the value (`MyButton`) still goes to the class.
- **Events**:
  - `@my-event` in a template → where it is fired. When the tag's class is known, its own dispatches (and its super
    classes') come first; otherwise every dispatch is listed, since events bubble.
  - the name in a dispatch → who listens (`@my-event` bindings and `addEventListener('my-event')`).
  - the name in `addEventListener('my-event')` → where it is fired.
- **Gutter icons** for the same links: on `scopedElements` keys, dispatch names, `addEventListener` names and
  `@event` attributes.
- **Properties**: Cmd/Ctrl+Click on `.prop`, `attribute` or `?attribute` of an element opens the property's
  declaration in the element's class (or the super class declaring it).
- **Hover** on a tag shows the class it resolves to, its file, where it is registered, and the element's API: its
  description, reactive properties (type and attribute), events, slots, CSS parts and CSS custom properties
  (`custom-elements.json`, or JSDoc `@cssprop`). On a property binding:
  its type, attribute, default value, JSDoc description and class. On `@my-event`: the classes firing it, the event
  type (`CustomEvent<{ id: number }>` or an `Event` subclass), the type of its `detail`, and whether it bubbles.
- **Lit Components tool window** (right side): every class with `scopedElements`, the elements it registers (a
  registered component shows its own elements in turn), the events it fires and those it listens to. Double-click
  or Enter opens the class.

### Refactoring
- **Find Usages** (Alt+F7) on a `scopedElements` key lists the tags using it.
- **Rename** (Shift+F6) a key renames the matching opening and closing tags in every template it applies to.
- **Find Usages** on a reactive property (its `static properties` entry, its `@property()` field, or the field of
  the same name) also lists its bindings in templates; **Rename** updates them: `.userName` becomes `.fullName`, and
  the default attribute `username` becomes `fullname`. An attribute set with `attribute: '…'` keeps its name.
  Rename opens the dialog for these properties instead of renaming in place.

### Completion
- `<` in a template suggests the tags available in `scopedElements` (inherited and spread entries included).
- `@` on an element suggests the events its class fires.
- Attribute names on an element suggest its class's reactive properties (`static properties`, the
  `static get properties()` getter, or `@property()`, inherited ones included; `state` properties are left out):
  `.prop=${…}` bindings, `attribute=""` (the lowercased name or the `attribute` option), and `?attribute=${…}` for
  `Boolean` properties. Properties already bound on the element are not suggested again.
- `slot="…"` on a child of a custom element suggests the slots of its class: `<slot name="…">` in its templates
  (and its super classes') and JSDoc `@slot` tags.
- `::part(…)` in a `` css`...` `` template, after a tag (`ui-button::part(…)`), suggests the parts of the class
  registered for that tag: `part="…"` and `exportparts="…"` in its templates, and JSDoc `@csspart` tags.
- `event.detail.` in an event handler suggests the keys of the detail objects the event is fired with: in
  `@my-event=${(e) => e.detail.…}` and in a method bound as `@my-event=${this.onSelect}`.

### Inspections (Settings → Editor → Inspections → JavaScript and TypeScript → Lit / Open WC)
- **Custom element is not declared in scopedElements**: the quick fix adds the entry with the real class (one
  registered elsewhere for that tag, a global definition, or a class named after the tag) and imports it.
  Globally defined elements are skipped unless you turn that option off. You can also ignore tag names by regex.
- **Unused scopedElements entry**: greys out entries no template uses, with a quick fix to remove them.
- **Event listened to but never fired** (weak warning): an `@my-event` binding that nothing in the project fires,
  often a typo. DOM events (`click`, `input`, …) are never reported.
- **Event fired but never listened to** (off by default).
- **Binding that doesn't set the Lit property**: `?size=${…}` on a property whose type isn't boolean, an attribute
  for a property declared with `attribute: false`, or an attribute named after a property whose attribute has
  another name (`maxcount` for `attribute: 'max-count'`). Quick fixes switch to the binding that works.
- **scopedElements declaration that has no effect**: not `static`, on a class without `ScopedElementsMixin`
  (when its whole hierarchy is known), a tag registered twice in the same object, or a value that isn't a custom
  element class.
- **Event listened to where it can't arrive** (weak warning): `@my-event` on an element that doesn't fire it,
  when every visible dispatch is created without `bubbles: true`. The quick fix adds `bubbles: true` when the event
  is fired in one place.
- **Unknown slot name** (weak warning): `slot="…"` naming no slot of the parent element's class.
- **Binding to a property the element doesn't have**: `.userNmae=${…}` when the element's class has no such
  property, field or accessor (DOM properties such as `.hidden` or `.ariaLabel` excepted), with *did you mean* for
  close names; an attribute (`lable="…"`) only when a property's attribute has a close name. Quick fixes use the
  closest name, or add the property to the class (an entry of `static properties`, an `@property()` field when the
  class uses decorators, or a new `static properties`). Classes with an unknown mixin in their hierarchy are skipped.
- **Event handler method that doesn't exist**: `@select=${this.onSelect}` when the class has no `onSelect`. The quick
  fix creates it before `render()`, typed with the event: `onSelect(event: CustomEvent<{ id: number }>)` in
  TypeScript, a JSDoc `@param` in JavaScript, `MouseEvent` for `click`. In TypeScript, which reports the missing
  member itself, only the quick fix is offered.
- **Event listened to where it can't arrive (no composed)** (weak warning): `@my-event` on an element that doesn't
  fire it and has no content in the template, so the event can only come from its shadow root, while every
  dispatch bubbles without `composed: true`: it stops at the shadow root. The quick fix adds `composed: true`.

### What the plugin understands
- `static scopedElements = {...}` and `static get scopedElements() { return {...}; }`, including getters with
  several `return` branches (each branch is a possible registry).
- Spreads: `...super.scopedElements`, `...OtherElement.scopedElements`, `...sharedConstObject`.
- Inheritance, including through mixins (`class A extends SomeMixin(Base)`), also when the mixin is applied in a
  variable (`const Mixed = SomeMixin(Base); class A extends Mixed {}`, imported or chained). A template in `Base.render()` also
  belongs to subclasses that don't redefine `render()` or call `super.render()`, with *their* `scopedElements`.
- **Sub render functions**: a template in a function or variable outside the class
  (`function renderRow() { return html`...` }`) belongs to every class calling it, directly or through other
  functions, in any file. A function no class calls is not checked.
- Ways to fire an event: `new CustomEvent('x')` / `new Event('x')`, helper calls such as `this.fire('x')`, and
  `Event` subclasses passing the name to `super('x')` (fired where they are instantiated).
- Event names: strings, `` `template` `` literals, and constants: variables, static fields, object properties
  (`Events.CHANGE`, also nested and `as const`), and enum members.
- Declared events, used when no dispatch is visible (for example in a library): JSDoc `@fires my-event` or
  `@event my-event` on the element class (the custom elements manifest convention), and entries of a TypeScript
  event map (`interface HTMLElementEventMap { 'my-event': CustomEvent }`). They count for navigation, completion,
  and the *never fired* inspection.
- **Elements of packages** (`node_modules`): imports of most packages resolve to TypeScript declarations
  (`button.d.ts`), which don't say which fields are reactive properties. The plugin reads the compiled JavaScript
  next to them instead (`button.js`), including decorators compiled to `__decorate([property(…)], …)` calls, and the
  package's `custom-elements.json` manifest (named by `customElements` in its `package.json`, or at its root or in
  `dist/`): properties and attributes, events, slots, CSS parts and custom properties. Tags a manifest defines
  globally resolve without `scopedElements`, and *Add to scopedElements* imports their class from the package
  (`import { SlButton } from 'ui-lib'`).
- JavaScript and TypeScript. Interpolations (`${...}`) and HTML comments in templates are ignored.

### Settings (Settings → Languages & Frameworks → Lit Scoped Elements)
- **Event helper functions**: functions whose first argument is a fired event's name (default `fire`, `emit`).
- **Event sources**: files and folders also searched for the code firing events, for example one package of
  `node_modules` (lighter than *Search libraries*) or a folder outside the project, such as a sibling package of a
  monorepo. Folders outside the project are indexed as the *Lit event sources* library (under *External Libraries*).
- **Search libraries**: also search `node_modules` for dispatches and global element definitions.

### Limits
- Tags built at runtime (`unsafeStatic`) aren't seen.
- A helper called with a constant event name is only found if its name contains `event`, `fire`, `emit`,
  `dispatch` or `listen`.
- Slots and parts are read from the templates written in the element class and its super classes: those rendered
  by functions outside the class aren't seen (and the *Unknown slot name* inspection then stays silent).
- The *Lit Components* tool window lists the project's own components, not those of packages.
- `detail` keys come from object literals passed as `detail`; a type written as a TypeScript type argument is shown
  on hover but its keys aren't completed.

## Build

Requires JDK 25. Gradle downloads one if none is installed.

```bash
./gradlew buildPlugin            # -> build/distributions/lit-scoped-elements-<version>.zip
./gradlew test
./gradlew runIde                 # starts a sandbox WebStorm with the plugin
./gradlew runIde -Pscreenshots   # regenerates the Marketplace screenshots in build/screenshots, then exits
```

`-Pscreenshots` adds a development-only tour (`src/screenshots`) that runs on a copy of `../sample-project`, triggers
each feature with the IDE's own actions, and paints the IDE windows to PNG. The published plugin never contains it.
The current screenshots are in [`docs/screenshots`](docs/screenshots).

UI tests (`src/testUi`, IntelliJ Starter + Driver) start a real WebStorm with the plugin zip installed, on a temporary
copy of `../sample-project`, and drive it: Go to Declaration, highlighting, Quick Documentation, the Lit Components
tool window, completion, Alt+Enter and Rename. They are not part of `test` or `check`:

```bash
./gradlew testUi                                                  # downloads WebStorm `platformVersion` the first time
./gradlew testUi -PuiTestIdePath=$HOME/Applications/WebStorm.app  # or uses an installed WebStorm
```

A WebStorm window opens for a few minutes; downloads, logs and screenshots go to `build/ui-test`. The completion and
Alt+Enter tests need the keyboard focus in that window: they are skipped when the screen is locked or another
application stays in front (macOS).

To build against a local WebStorm instead of downloading it, and reuse its bundled JDK:

```bash
export JAVA_HOME=~/Applications/WebStorm.app/Contents/jbr/Contents/Home
./gradlew buildPlugin -PlocalIdePath=$HOME/Applications/WebStorm.app \
  -Porg.gradle.java.installations.paths=$JAVA_HOME
```

## Install

*Settings → Plugins → ⚙ → Install Plugin from Disk…* → select the zip from `build/distributions`.
