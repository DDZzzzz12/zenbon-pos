package org.example.project.testutils

import org.example.project.features.employee.data.service.GroupCapabilityResolver

/** The real capability resolver over the engine, as the server wires it. */
fun testGroupCapabilityResolver(): GroupCapabilityResolver = GroupCapabilityResolver(testPermissionGroupRepository(), testTransactor())
