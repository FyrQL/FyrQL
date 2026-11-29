/*
 * Copyright 2026 the FyrQL authors
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * This Source Code Form is "Incompatible With Secondary Licenses", as
 * defined by the Mozilla Public License, v. 2.0.
 */

package net.fyrql.test;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The BOM names every published module, which are all modules of the build but those that set maven.deploy.skip (the
 * tests, the benchmarks and the JARs with everything, which the release on GitHub carries), in the version of the
 * build, and has no parent, so that an import brings no versions of other libraries along.
 */
class BomTest {

    private static final Path ROOT = Path.of("..").toAbsolutePath().normalize();

    @Test
    void namesEveryPublishedModuleInTheVersionOfTheBuild() throws Exception {
        Element root = read(ROOT.resolve("pom.xml"));
        Element bom = read(ROOT.resolve("fyrql-bom/pom.xml"));

        assertNull(child(bom, "parent"), "the BOM has no parent");
        assertEquals(text(root, "groupId"), text(bom, "groupId"));
        assertEquals(text(root, "version"), text(bom, "version"), "the version of the BOM");

        Set<String> published = new TreeSet<>();
        for (Element module : children(child(root, "modules"), "module")) {
            String name = module.getTextContent().trim();
            if (!name.equals("fyrql-bom") && !skipsDeploy(read(ROOT.resolve(name).resolve("pom.xml")))) {
                published.add(name);
            }
        }
        Set<String> listed = new TreeSet<>();
        Element management = child(child(bom, "dependencyManagement"), "dependencies");
        for (Element dependency : children(management, "dependency")) {
            assertEquals(text(root, "groupId"), text(dependency, "groupId"));
            assertEquals("${project.version}", text(dependency, "version"), text(dependency, "artifactId"));
            listed.add(text(dependency, "artifactId"));
        }
        assertEquals(published, listed, "the modules in the BOM");
    }

    private static boolean skipsDeploy(Element pom) {
        Element properties = child(pom, "properties");
        Element skip = properties == null ? null : child(properties, "maven.deploy.skip");
        return skip != null && skip.getTextContent().trim().equals("true");
    }

    private static Element read(Path pom) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document document = factory.newDocumentBuilder().parse(pom.toFile());
        return document.getDocumentElement();
    }

    private static Element child(Element parent, String name) {
        List<Element> found = children(parent, name);
        return found.isEmpty() ? null : found.getFirst();
    }

    private static List<Element> children(Element parent, String name) {
        List<Element> found = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element element && element.getTagName().equals(name)) {
                found.add(element);
            }
        }
        return found;
    }

    private static String text(Element parent, String name) {
        return child(parent, name).getTextContent().trim();
    }
}
