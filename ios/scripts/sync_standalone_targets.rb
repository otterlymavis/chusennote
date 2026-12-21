#!/usr/bin/env ruby
# Creates or updates the standalone app target (ChusennoteLocal), its unit-test
# target (ChusennoteLocalTests), and their shared scheme in Chusennote.xcodeproj.
#
# The standalone app compiles every source of the server-backed app plus
# Chusennote/Standalone/**, with the STANDALONE compilation condition. Re-run
# after adding or removing files under Chusennote/Standalone or
# Tests/Standalone:
#
#   cd ios && ruby scripts/sync_standalone_targets.rb
#
# Requires the xcodeproj gem (bundled with CocoaPods): gem install xcodeproj
require "xcodeproj"

IOS_DIR = File.expand_path("..", __dir__)
PROJECT_PATH = File.join(IOS_DIR, "Chusennote.xcodeproj")
APP_NAME = "ChusennoteLocal"
TESTS_NAME = "ChusennoteLocalTests"

project = Xcodeproj::Project.open(PROJECT_PATH)
server_app = project.targets.find { |t| t.name == "Chusennote" } or abort("Chusennote target not found")

def group_for(project, relative_dir)
  relative_dir.split("/").reduce(project.main_group) do |parent, component|
    parent.children.find { |child| child.respond_to?(:path) && child.path == component && child.is_a?(Xcodeproj::Project::Object::PBXGroup) } ||
      parent.new_group(component, component)
  end
end

def file_ref(project, relative_path)
  group = group_for(project, File.dirname(relative_path))
  name = File.basename(relative_path)
  group.files.find { |f| f.path == name } || group.new_reference(name)
end

def configure(target, settings)
  target.build_configurations.each do |config|
    settings.each { |key, value| config.build_settings[key] = value }
    yield config if block_given?
  end
end

# --- App target -------------------------------------------------------------
app = project.targets.find { |t| t.name == APP_NAME } ||
      project.new_target(:application, APP_NAME, :ios, "17.0", nil, :swift)

configure(app, {
  "PRODUCT_NAME" => APP_NAME,
  "PRODUCT_BUNDLE_IDENTIFIER" => "com.chusennote.local",
  "INFOPLIST_FILE" => "Chusennote/Standalone/Info.plist",
  "GENERATE_INFOPLIST_FILE" => "NO",
  "ASSETCATALOG_COMPILER_APPICON_NAME" => "AppIcon",
  "CODE_SIGN_STYLE" => "Automatic",
  "CURRENT_PROJECT_VERSION" => "1",
  "MARKETING_VERSION" => "0.1.0",
  "IPHONEOS_DEPLOYMENT_TARGET" => "17.0",
  "SWIFT_VERSION" => "5.0",
  "SWIFT_EMIT_LOC_STRINGS" => "YES",
  "TARGETED_DEVICE_FAMILY" => "1,2",
}) do |config|
  team = server_app.build_configurations.first.build_settings["DEVELOPMENT_TEAM"]
  config.build_settings["DEVELOPMENT_TEAM"] = team if team
  base = config.name == "Debug" ? "DEBUG STANDALONE" : "STANDALONE"
  config.build_settings["SWIFT_ACTIVE_COMPILATION_CONDITIONS"] = base
  config.build_settings.delete("CODE_SIGN_ENTITLEMENTS")
end

standalone_sources = Dir.chdir(IOS_DIR) { Dir.glob("Chusennote/Standalone/**/*.swift").sort }
shared_sources = server_app.source_build_phase.files.map(&:file_ref).compact
wanted_sources = shared_sources + standalone_sources.map { |path| file_ref(project, path) }

app.source_build_phase.files.to_a.each do |build_file|
  app.source_build_phase.remove_build_file(build_file) unless wanted_sources.include?(build_file.file_ref)
end
wanted_sources.each do |ref|
  app.source_build_phase.add_file_reference(ref, true) unless app.source_build_phase.files_references.include?(ref)
end

assets = server_app.resources_build_phase.files.map(&:file_ref).compact
assets.each do |ref|
  app.resources_build_phase.add_file_reference(ref, true) unless app.resources_build_phase.files_references.include?(ref)
end
# The standalone Info.plist is processed via INFOPLIST_FILE, never copied.
info_ref = file_ref(project, "Chusennote/Standalone/Info.plist")
app.resources_build_phase.files.to_a.each do |build_file|
  app.resources_build_phase.remove_build_file(build_file) if build_file.file_ref == info_ref
end

# --- Unit tests ---------------------------------------------------------------
tests = project.targets.find { |t| t.name == TESTS_NAME } ||
        project.new_target(:unit_test_bundle, TESTS_NAME, :ios, "17.0", nil, :swift)
tests.add_dependency(app) unless tests.dependencies.any? { |d| d.target == app }

configure(tests, {
  "PRODUCT_NAME" => TESTS_NAME,
  "PRODUCT_BUNDLE_IDENTIFIER" => "com.chusennote.local.tests",
  "GENERATE_INFOPLIST_FILE" => "YES",
  "CODE_SIGN_STYLE" => "Automatic",
  "IPHONEOS_DEPLOYMENT_TARGET" => "17.0",
  "SWIFT_VERSION" => "5.0",
  "BUNDLE_LOADER" => "$(TEST_HOST)",
  "TEST_HOST" => "$(BUILT_PRODUCTS_DIR)/#{APP_NAME}.app/$(BUNDLE_EXECUTABLE_FOLDER_PATH)/#{APP_NAME}",
}) do |config|
  config.build_settings["SWIFT_ACTIVE_COMPILATION_CONDITIONS"] = config.name == "Debug" ? "DEBUG STANDALONE" : "STANDALONE"
end

test_sources = Dir.chdir(IOS_DIR) { Dir.glob("Tests/Standalone/*.swift").sort }.map { |path| file_ref(project, path) }
tests.source_build_phase.files.to_a.each do |build_file|
  tests.source_build_phase.remove_build_file(build_file) unless test_sources.include?(build_file.file_ref)
end
test_sources.each do |ref|
  tests.source_build_phase.add_file_reference(ref, true) unless tests.source_build_phase.files_references.include?(ref)
end
fixtures = Dir.chdir(IOS_DIR) { Dir.glob("Tests/Standalone/*.json").sort }.map { |path| file_ref(project, path) }
fixtures.each do |ref|
  tests.resources_build_phase.add_file_reference(ref, true) unless tests.resources_build_phase.files_references.include?(ref)
end
# The recorder script lives beside its fixture but is not part of any target.
file_ref(project, "Tests/Standalone/golden_recorder.py")

project.save

# --- Shared scheme ----------------------------------------------------------
scheme = Xcodeproj::XCScheme.new
scheme.configure_with_targets(app, tests)
scheme.test_action.code_coverage_enabled = false
scheme.save_as(PROJECT_PATH, APP_NAME, true)

puts "#{APP_NAME}: #{app.source_build_phase.files.count} sources; #{TESTS_NAME}: #{tests.source_build_phase.files.count} sources, #{fixtures.count} fixtures"
