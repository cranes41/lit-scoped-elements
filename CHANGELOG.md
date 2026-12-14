# Changelog

The notes shown on JetBrains Marketplace and in the IDE come from `CHANGE_NOTES.html`: keep both in step.

## 1.3.0 – 2026-12-14

- Elements of packages: properties, events, slots and parts are read from the compiled JavaScript next to the
  TypeScript declarations imports resolve to (decorators compiled to `__decorate` calls included), and from the
  package's `custom-elements.json` manifest. Tags a manifest defines globally resolve, and adding one to
  `scopedElements` imports it from the package.
- Hover on a tag shows the element's API: properties, events, slots, CSS parts and CSS custom properties.
- New inspection: bindings to a property the element doesn't have (`.userNmae`), with *did you mean* and a quick fix
  adding the property to the class.
- New inspection: `@event=${this.onX}` when the method doesn't exist; the quick fix creates it, typed with the event.
- New inspection: events listened to where they can't arrive because they aren't `composed`; the quick fix adds
  `composed: true`.

## 1.2.1 – 2026-12-14

- No longer uses deprecated or experimental IntelliJ Platform API (reported by the Plugin Verifier).

## 1.2.0 – 2026-11-28

- Cmd/Ctrl+Click on a property binding (`.prop`, `attribute`, `?attribute`) opens the property's declaration; hover
  shows its type, attribute, default value and description.
- Find Usages and Rename of a reactive property include its bindings in templates.
- Hover on `@my-event` shows the classes firing it, its type, its `detail` type and whether it bubbles;
  `event.detail.` completes the detail keys in event handlers.
- Completion of `slot="…"` and of `::part(…)` names; inspection for unknown slot names.
- New inspections: bindings that don't set the property (`?` on a non-boolean, `attribute: false`, another attribute
  name), `scopedElements` declarations that have no effect, and events listened to where they can't arrive because
  they don't bubble.
- The *Lit Components* tool window lists the components, the elements they register and their events.

## 1.1.1 – 2026-11-22

- Completion of an element's reactive properties in templates: `.prop=${…}`, `attribute=""` and `?attribute=${…}`
  for `Boolean` properties. Properties come from `static properties`, the `get properties()` getter and `@property`,
  inherited ones included; `state` properties and those already bound on the tag are left out.
- Events declared with JSDoc `@fires` / `@event` or in a TypeScript `…EventMap` interface are recognized, as are event
  names in `as const` and `satisfies` objects.
- Settings can list files or folders, such as a package in `node_modules`, that are searched for fired events.
- Event targets in JavaScript code are shown with their call, file and line.
- Renaming a `scopedElements` key also renames the keys registering the same tag for a template it shares (a base
  class and a subclass), so no class loses its element.
- Rename refuses names that aren't valid custom element names.
- Event names longer than 64 characters are found (no false "Nothing in the project fires" warning).
- Find Usages of a `scopedElements` key stops searching as soon as it has what it needs.

## 1.1.0 – 2026-11-19

- Find Usages and Rename of `scopedElements` keys, updating the tags in templates.
- Completion of scoped tag names and of the events an element fires.
- New inspections: unused `scopedElements` entries, events never fired, and events never listened to.
- The quick fix adds the element class and its import.
- Gutter icons and quick documentation for tags and events.
- Elements defined with `customElements.define` or `@customElement` are recognized.
- Events fired by helper calls, `Event` subclasses, and template literal names are recognized.
- Mixins applied through a variable are followed.
- Faster searches with a dedicated index.

## 1.0.0 – 2026-11-18

- Navigation from template tags to `scopedElements` classes, and between events and their listeners.
- Inspection for custom elements missing from `scopedElements`.
