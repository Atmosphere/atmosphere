/*
 * Copyright 2008-2026 Async-IO.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package org.atmosphere.room.auth;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Annotation for {@link org.atmosphere.cpr.AtmosphereHandler} and
 * {@link org.atmosphere.config.service.ManagedService} classes to declare
 * authorization requirements for room operations. It applies to all the rooms
 * of the application, whichever handler declares it: when several authorizers
 * are declared, all of them have to agree. If one cannot be created, every
 * operation is refused.
 *
 * <p>A handler that does not declare one inherits all those of its superclasses
 * and interfaces. For a handler behind a JDK proxy, declare it on an interface.</p>
 *
 * <pre>{@code
 * @RoomAuth(authorizer = MyAuthorizer.class)
 * public class ChatHandler extends OnMessage<String> {
 *     // ...
 * }
 * }</pre>
 *
 * @since 4.0
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RoomAuth {

    /**
     * The authorizer class to use for room operations.
     */
    Class<? extends RoomAuthorizer> authorizer();
}
